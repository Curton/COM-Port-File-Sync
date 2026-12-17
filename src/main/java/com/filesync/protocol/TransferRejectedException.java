package com.filesync.protocol;

import java.io.IOException;

/**
 * Recoverable protocol- or receiver-state rejection of an already-received file transfer (e.g.
 * missing or drifted base file, size/decode failure, or MD5/manifest mismatch). The wire stream
 * itself is healthy and aligned, so the receiver records the write failure for the affected path
 * and keeps the session alive instead of escalating to a link/communication failure.
 */
public class TransferRejectedException extends IOException {

    public TransferRejectedException(String message) {
        super(message);
    }

    public TransferRejectedException(String message, Throwable cause) {
        super(message, cause);
    }
}
