package com.opsassistant.infrastructure.sftp;

public class SftpException extends RuntimeException {
    public enum ErrorKind {
        HOST_UNREACHABLE,
        AUTH_FAILED,
        HOST_KEY_REJECTED,
        HOST_KEY_MISMATCH,
        PRIVATE_KEY_INVALID,
        REMOTE_PATH_ERROR,
        PERMISSION_DENIED,
        LOCAL_FILE_ERROR,
        TRANSFER_INTERRUPTED,
        VERIFICATION_FAILED,
        CONFLICT,
        NOT_CONNECTED,
        UNKNOWN
    }

    private final ErrorKind kind;
    private final String userMessage;
    private final String technicalDetail;

    public SftpException(ErrorKind kind, String userMessage, String technicalDetail, Throwable cause) {
        super(userMessage, cause);
        this.kind = kind;
        this.userMessage = userMessage;
        this.technicalDetail = technicalDetail;
    }

    public SftpException(ErrorKind kind, String userMessage, String technicalDetail) {
        this(kind, userMessage, technicalDetail, null);
    }

    public ErrorKind getKind() { return kind; }
    public String getUserMessage() { return userMessage; }
    public String getTechnicalDetail() { return technicalDetail; }
}
