package org.musiccloud.lite;

import java.io.IOException;

/** HTTP 非 2xx 响应；保留状态码供 503 降级与 401 刷新判断。 */
final class HttpStatusException extends IOException {
    final int status;

    HttpStatusException(int status, String message) {
        super(message == null || message.isEmpty() ? "HTTP " + status : message);
        this.status = status;
    }
}
