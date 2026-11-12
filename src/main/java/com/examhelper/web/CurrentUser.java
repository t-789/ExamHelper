package com.examhelper.web;

import com.examhelper.model.Models.UserRow;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 同步请求内的当前用户。异步生成线程禁止依赖此组件，
 * 需要归属时从数据库读取 course/task 的 owner。
 */
@Component
public class CurrentUser {

    public UserRow get() {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) {
            return null;
        }
        Object value = attrs.getRequest().getAttribute(AuthInterceptor.USER_ATTR);
        return value instanceof UserRow user ? user : null;
    }

    public String id() {
        UserRow user = get();
        return user == null ? null : user.id();
    }

    public boolean isAdmin() {
        UserRow user = get();
        return user != null && "ADMIN".equals(user.role());
    }
}