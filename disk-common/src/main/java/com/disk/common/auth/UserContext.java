package com.disk.common.auth;

/**
 * 请求级用户上下文。
 * 注意：Tomcat 线程池会复用工作线程，必须在 Interceptor.afterCompletion 中调用 clear()，防止 ThreadLocal 内存泄漏与串号。
 */
public final class UserContext {

    private static final ThreadLocal<JwtService.TokenPrincipal> HOLDER = new ThreadLocal<>();

    private UserContext() {}

    public static void set(JwtService.TokenPrincipal principal) {
        HOLDER.set(principal);
    }

    public static JwtService.TokenPrincipal get() {
        return HOLDER.get();
    }

    public static long requireUserId() {
        JwtService.TokenPrincipal principal = HOLDER.get();
        if (principal == null) {
            throw new IllegalStateException("No authenticated user bound to current thread");
        }
        return principal.userId();
    }

    public static void clear() {
        HOLDER.remove();
    }
}
