package com.disk.common.concurrency;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.luaj.vm2.Globals;
import org.luaj.vm2.LuaTable;
import org.luaj.vm2.LuaValue;
import org.luaj.vm2.Varargs;
import org.luaj.vm2.lib.VarArgFunction;
import org.luaj.vm2.lib.jse.JsePlatform;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 使用嵌入式 LuaJ 解释器加载并执行 resources/lua/ 下的全部 5 个生产 Lua 脚本（模拟 Redis 键值与 ZSET 命令语义），
 * 验证锁释放、配额预扣与保留 TTL 回滚、以及基于 ZSET 独立租约的上传并发限流与宕机死租约独立回收逻辑。
 */
class RedisLuaScriptsExecutionTest {

    private Map<String, String> kvStore;
    private Map<String, Map<String, Double>> zsetStore;
    private Map<String, Long> pttlStore;

    @BeforeEach
    void setUp() {
        kvStore = new HashMap<>();
        zsetStore = new HashMap<>();
        pttlStore = new HashMap<>();
    }

    @Test
    void lockReleaseLuaShouldOnlyDeleteWhenTokenMatches() throws IOException {
        kvStore.put("lock:job", "token-owner");

        assertThat(evalLua("lua/lock_release.lua", List.of("lock:job"), List.of("token-intruder")).tolong())
                .isEqualTo(0L);
        assertThat(kvStore).containsEntry("lock:job", "token-owner");

        assertThat(evalLua("lua/lock_release.lua", List.of("lock:job"), List.of("token-owner")).tolong())
                .isEqualTo(1L);
        assertThat(kvStore).doesNotContainKey("lock:job");
    }

    @Test
    void quotaReserveAndRollbackLuaShouldEnforceLimitClampZeroAndPreserveTtl() throws IOException {
        String key = "disk:quota:used:1";

        assertThat(evalLua("lua/quota_reserve.lua", List.of(key), List.of("100", "500")).tolong())
                .isEqualTo(-1L);

        kvStore.put(key, "200");
        pttlStore.put(key, 600_000L);

        assertThat(evalLua("lua/quota_reserve.lua", List.of(key), List.of("250", "500")).tolong())
                .isEqualTo(1L);
        assertThat(kvStore.get(key)).isEqualTo("450");
        assertThat(pttlStore.get(key)).isEqualTo(600_000L);

        assertThat(evalLua("lua/quota_reserve.lua", List.of(key), List.of("51", "500")).tolong())
                .isEqualTo(0L);

        assertThat(evalLua("lua/quota_rollback.lua", List.of(key), List.of("250")).tolong())
                .isEqualTo(200L);
        assertThat(kvStore.get(key)).isEqualTo("200");
        assertThat(pttlStore.get(key)).isEqualTo(600_000L);

        assertThat(evalLua("lua/quota_rollback.lua", List.of(key), List.of("999")).tolong())
                .isEqualTo(0L);
        assertThat(kvStore.get(key)).isEqualTo("0");
        assertThat(pttlStore.get(key)).isEqualTo(600_000L);
    }

    @Test
    void uploadConcurrencyZsetLeaseLuaShouldEnforceLimitsAndReclaimCrashedLeasesUnderContinuousTraffic() throws IOException {
        String u1 = "disk:upload:lease:user:1";
        String u2 = "disk:upload:lease:user:2";
        String global = "disk:upload:lease:global";

        // 单用户上限 2，全局上限 2
        // t=1000ms: u1 占用 1 个租约 (p1, 到期 5000ms) -> 模拟所在节点随后崩溃永不调用 release
        assertThat(evalLua("lua/upload_concurrency_acquire.lua",
                List.of(u1, global), List.of("2", "2", "1000", "5000", "p1", "360")).tolong())
                .isEqualTo(1L);

        // t=3000ms: u2 占用第 2 个全局租约 (p2, 到期 9000ms)，刷新了 global key 的容器 EXPIRE
        assertThat(evalLua("lua/upload_concurrency_acquire.lua",
                List.of(u2, global), List.of("2", "2", "3000", "9000", "p2", "360")).tolong())
                .isEqualTo(1L);

        // t=4000ms: 全局已满 (p1 + p2 = 2)，u2 再次申请触发全局超限 -1
        assertThat(evalLua("lua/upload_concurrency_acquire.lua",
                List.of(u2, global), List.of("2", "2", "4000", "10000", "p3", "360")).tolong())
                .isEqualTo(-1L);

        // t=5500ms: 尽管 u2 刚刚刷新过 global 容器 TTL，但 p1 的独立租约分数 (5000) 已到期，应被 ZREMRANGEBYSCORE 精准回收并放行 p3！
        assertThat(evalLua("lua/upload_concurrency_acquire.lua",
                List.of(u2, global), List.of("2", "2", "5500", "11500", "p3", "360")).tolong())
                .isEqualTo(1L);

        // 此时 u2 已达单用户上限 2 (p2 + p3)，再申请返回单用户超限 0
        assertThat(evalLua("lua/upload_concurrency_acquire.lua",
                List.of(u2, global), List.of("2", "2", "5600", "11600", "p4", "360")).tolong())
                .isEqualTo(0L);

        // 按 permitToken 幂等释放 p2 与 p3（重复释放 p2 不会误删 p3）
        evalLua("lua/upload_concurrency_release.lua", List.of(u2, global), List.of("p2"));
        evalLua("lua/upload_concurrency_release.lua", List.of(u2, global), List.of("p2"));
        assertThat(zsetStore.get(u2)).containsOnlyKeys("p3");

        evalLua("lua/upload_concurrency_release.lua", List.of(u2, global), List.of("p3"));
        assertThat(zsetStore).doesNotContainKey(u2).doesNotContainKey(global);
    }

    private LuaValue evalLua(String classpathLocation, List<String> keys, List<String> argv) throws IOException {
        String script = new String(new ClassPathResource(classpathLocation).getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
        Globals globals = JsePlatform.standardGlobals();

        LuaTable keysTable = new LuaTable();
        for (int i = 0; i < keys.size(); i++) {
            keysTable.set(i + 1, LuaValue.valueOf(keys.get(i)));
        }
        globals.set("KEYS", keysTable);

        LuaTable argvTable = new LuaTable();
        for (int i = 0; i < argv.size(); i++) {
            argvTable.set(i + 1, LuaValue.valueOf(argv.get(i)));
        }
        globals.set("ARGV", argvTable);

        LuaTable redisTable = new LuaTable();
        redisTable.set("call", new VarArgFunction() {
            @Override
            public Varargs invoke(Varargs args) {
                String cmd = args.checkjstring(1).toUpperCase();
                String key = args.narg() >= 2 ? args.checkjstring(2) : "";
                return switch (cmd) {
                    case "GET" -> {
                        String val = kvStore.get(key);
                        yield val != null ? LuaValue.valueOf(val) : LuaValue.FALSE;
                    }
                    case "SET" -> {
                        kvStore.put(key, args.arg(3).tojstring());
                        pttlStore.remove(key);
                        yield LuaValue.valueOf("OK");
                    }
                    case "PSETEX" -> {
                        long ms = args.checklong(3);
                        kvStore.put(key, args.arg(4).tojstring());
                        pttlStore.put(key, ms);
                        yield LuaValue.valueOf("OK");
                    }
                    case "PTTL" -> LuaValue.valueOf(pttlStore.getOrDefault(key, -1L));
                    case "EXPIRE" -> {
                        long sec = args.checklong(3);
                        if (kvStore.containsKey(key) || zsetStore.containsKey(key)) {
                            pttlStore.put(key, sec * 1000L);
                            yield LuaValue.valueOf(1);
                        }
                        yield LuaValue.valueOf(0);
                    }
                    case "INCRBY" -> {
                        long delta = args.checklong(3);
                        long next = Long.parseLong(kvStore.getOrDefault(key, "0")) + delta;
                        kvStore.put(key, String.valueOf(next));
                        yield LuaValue.valueOf(next);
                    }
                    case "DEL" -> {
                        pttlStore.remove(key);
                        boolean removedKv = kvStore.remove(key) != null;
                        boolean removedZset = zsetStore.remove(key) != null;
                        yield LuaValue.valueOf((removedKv || removedZset) ? 1 : 0);
                    }
                    case "ZADD" -> {
                        double score = args.checkdouble(3);
                        String member = args.checkjstring(4);
                        Map<String, Double> zset = zsetStore.computeIfAbsent(key, k -> new HashMap<>());
                        boolean isNew = !zset.containsKey(member);
                        zset.put(member, score);
                        yield LuaValue.valueOf(isNew ? 1 : 0);
                    }
                    case "ZREM" -> {
                        String member = args.checkjstring(3);
                        Map<String, Double> zset = zsetStore.get(key);
                        if (zset == null) {
                            yield LuaValue.valueOf(0);
                        }
                        boolean removed = zset.remove(member) != null;
                        if (zset.isEmpty()) {
                            zsetStore.remove(key);
                        }
                        yield LuaValue.valueOf(removed ? 1 : 0);
                    }
                    case "ZCARD" -> {
                        Map<String, Double> zset = zsetStore.get(key);
                        yield LuaValue.valueOf(zset == null ? 0 : zset.size());
                    }
                    case "ZREMRANGEBYSCORE" -> {
                        String minStr = args.checkjstring(3);
                        String maxStr = args.checkjstring(4);
                        double min = "-inf".equalsIgnoreCase(minStr) ? Double.NEGATIVE_INFINITY : Double.parseDouble(minStr);
                        double max = "+inf".equalsIgnoreCase(maxStr) ? Double.POSITIVE_INFINITY : Double.parseDouble(maxStr);
                        Map<String, Double> zset = zsetStore.get(key);
                        if (zset == null) {
                            yield LuaValue.valueOf(0);
                        }
                        int before = zset.size();
                        zset.entrySet().removeIf(e -> e.getValue() >= min && e.getValue() <= max);
                        int removed = before - zset.size();
                        if (zset.isEmpty()) {
                            zsetStore.remove(key);
                        }
                        yield LuaValue.valueOf(removed);
                    }
                    default -> throw new UnsupportedOperationException("Unsupported mock Redis command: " + cmd);
                };
            }
        });
        globals.set("redis", redisTable);

        return globals.load(script, classpathLocation).call();
    }
}
