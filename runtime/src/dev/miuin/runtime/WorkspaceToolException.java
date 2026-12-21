package dev.miuin.runtime;

/**
 * User-facing failure of a typed Runtime workspace tool. Messages are concise Chinese text that
 * never include host paths, commands, or file content.
 */
final class WorkspaceToolException extends Exception {

    private static final long serialVersionUID = 1L;

    enum Kind {
        ERROR,
        CANCELLED,
        TIMEOUT,
        BUSY
    }

    final Kind kind;

    WorkspaceToolException(Kind kind, String userMessage) {
        super(userMessage == null ? "工作区操作失败，请重试。" : userMessage);
        this.kind = kind == null ? Kind.ERROR : kind;
    }

    static WorkspaceToolException error(String message) {
        return new WorkspaceToolException(Kind.ERROR, message);
    }

    static WorkspaceToolException cancelled(String message) {
        return new WorkspaceToolException(Kind.CANCELLED, message);
    }

    static WorkspaceToolException timeout(String message) {
        return new WorkspaceToolException(Kind.TIMEOUT, message);
    }

    static WorkspaceToolException busy(String message) {
        return new WorkspaceToolException(Kind.BUSY, message);
    }
}
