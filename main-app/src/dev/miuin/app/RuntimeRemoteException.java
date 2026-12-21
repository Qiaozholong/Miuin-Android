package dev.miuin.app;

import java.io.IOException;

/**
 * User-safe failure carrying a stable machine code and a concise Chinese message.
 * Never includes internal paths, commands, or secrets.
 */
final class RuntimeRemoteException extends IOException {

    final String code;
    final String userMessage;

    RuntimeRemoteException(String code, String userMessage) {
        super(userMessage == null ? "Miuin Runtime 暂不可用。" : userMessage);
        this.code = code == null ? "ERROR" : code;
        this.userMessage = userMessage == null ? "Miuin Runtime 暂不可用。" : userMessage;
    }
}
