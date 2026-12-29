package org.musiccloud.lite;

import java.io.IOException;

/** 本地无会话，或 refresh 已失败；调用方应回到登录页。 */
final class SessionExpiredException extends IOException {
    SessionExpiredException() {
        super("登录已过期，请重新登录。");
    }

    SessionExpiredException(Throwable cause) {
        super("登录已过期，请重新登录。", cause);
    }
}
