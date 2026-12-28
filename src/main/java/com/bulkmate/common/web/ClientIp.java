package com.bulkmate.common.web;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

public final class ClientIp {
    private ClientIp() {}

    /** Remote address as resolved by the servlet container (honours server.forward-headers-strategy only). */
    public static String current() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        return attrs instanceof ServletRequestAttributes s ? of(s.getRequest()) : null;
    }

    public static String of(HttpServletRequest req) {
        return req.getRemoteAddr();
    }
}
