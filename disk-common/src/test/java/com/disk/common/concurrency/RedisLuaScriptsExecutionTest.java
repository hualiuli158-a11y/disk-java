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
 * 使用嵌入式 Lua 虚拟机直接加载并执行 resources/lua/ 下的全部 5 个生产 Lua 脚本，
 * 验证分布式锁释放、配额原子预扣与保留 TTL 回滚、上传双维度并发限流脚本的分支正确性。
 */
class RedisLuaScriptsExecutionTest {

    private Map<String, String> kvStore;
    private Map<String, Long> pttlStore;

    @BeforeEach
    void setUp() {
        kvStore = new HashMap<>();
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

        // 1. 未初始化时返回 -1
        assertThat(evalLua("lua/quota_reserve.lua", List.of(key), List.of("100", "500")).tolong())
                .isEqualTo(-1L);

        // 2. 初始化配额与 TTL 后正常预扣与超限拦截
        kvStore.put(key, "200");
        pttlStore.put(key, 600_000L);

        assertThat(evalLua("lua/quota_reserve.lua", List.of(key), List.of("250", "500")).tolong())
                .isEqualTo(1L);
        assertThat(kvStore.get(key)).isEqualTo("450");
        assertThat(pttlStore.get(key)).isEqualTo(600_000L);

        assertThat(evalLua("lua/quota_reserve.lua", List.of(key), List.of("51", "500")).tolong())
                .isEqualTo(0L);
        assertThat(kvStore.get(key)).isEqualTo("450");

        // 3. 回滚时保持原有 TTL 不丢失，且超额回滚钳制到 0 不出现负数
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
    void uploadConcurrencyAcquireAndReleaseLuaShouldGuardUserAndGlobalLimits() throws IOException {
        String u1 = "disk:upload:inflight:user:1";
        String u2 = "disk:upload:inflight:user:2";
        String global = "disk:upload:inflight:global";

        // 单用户上限 2，全局上限 3
        assertThat(evalLua("lua/upload_concurrency_acquire.lua", List.of(u1, global), List.of("2", "3", "300")).tolong())
                .isEqualTo(1L);
        assertThat(evalLua("lua/upload_concurrency_acquire.lua", List.of(u1, global), List.of("2", "3", "300")).tolong())
                .isEqualTo(1L);
        // u1 第 3 次请求触发单用户超限 (0)，且不污染全局计数
        assertThat(evalLua("lua/upload_concurrency_acquire.lua", List.of(u1, global), List.of("2", "3", "300")).tolong())
                .isEqualTo(0L);
        assertThat(kvStore.get(global)).isEqualTo("2");

        // u2 占满全局第 3 个名额后，再次请求触发全局超限 (-1)
        assertThat(evalLua("lua/upload_concurrency_acquire.lua", List.of(u2, global), List.of("2", "3", "300")).tolong())
                .isEqualTo(1L);
        assertThat(evalLua("lua/upload_concurrency_acquire.lua", List.of(u2, global), List.of("2", "3", "300")).tolong())
                .isEqualTo(-1L);

        // 释放名额直到归零时自动清理 key
        evalLua("lua/upload_concurrency_release.lua", List.of(u2, global), List.of());
        assertThat(kvStore).doesNotContainKey(u2);
        assertThat(kvStore.get(global)).isEqualTo("2");

        evalLua("lua/upload_concurrency_release.lua", List.of(u1, global), List.of());
        evalLua("lua/upload_concurrency_release.lua", List.of(u1, global), List.of());
        assertThat(kvStore).doesNotContainKey(u1).doesNotContainKey(global);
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
                        if (kvStore.containsKey(key)) {
                            pttlStore.put(key, sec * 1000L);
                            yield LuaValue.valueOf(1);
                        }
                        yield LuaValue.valueOf(0);
                    }
                    case "INCR" -> {
                        long next = Long.parseLong(kvStore.getOrDefault(key, "0")) + 1L;
                        kvStore.put(key, String.valueOf(next));
                        yield LuaValue.valueOf(next);
                    }
                    case "INCRBY" -> {
                        long delta = args.checklong(3);
                        long next = Long.parseLong(kvStore.getOrDefault(key, "0")) + delta;
                        kvStore.put(key, String.valueOf(next));
                        yield LuaValue.valueOf(next);
                    }
                    case "DECR" -> {
                        long next = Long.parseLong(kvStore.getOrDefault(key, "0")) - 1L;
                        kvStore.put(key, String.valueOf(next));
                        yield LuaValue.valueOf(next);
                    }
                    case "DEL" -> {
                        pttlStore.remove(key);
                        yield LuaValue.valueOf(kvStore.remove(key) != null ? 1 : 0);
                    }
                    default -> throw new UnsupportedOperationException("Unsupported mock Redis command: " + cmd);
                };
            }
        });
        globals.set("redis", redisTable);

        return globals.load(script, classpathLocation).call();
    }
}
