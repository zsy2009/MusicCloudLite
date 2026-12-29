package org.musiccloud.lite;

import java.io.IOException;

/** 会话持久化抽象：生产实现是 Keystore 加密的 AuthStore，测试可替换为内存实现。 */
interface SessionVault {
    Tokens readTokens();

    long readUserId();

    String readUsername();

    void saveSession(Tokens tokens, long userId, String username) throws IOException;

    void saveTokens(Tokens tokens) throws IOException;

    void saveProfile(long userId, String username);

    void clear();
}
