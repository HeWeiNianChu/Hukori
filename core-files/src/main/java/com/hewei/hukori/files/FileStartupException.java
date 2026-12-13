package com.hewei.hukori.files;

import java.io.IOException;

/** A startup failure, distinct from an operation which may already have changed a file. */
public final class FileStartupException extends IOException {
    public enum Stage { IMAGE_CAPTURE, IMAGE_PREPARE, ROOT_LAUNCH, HANDSHAKE, ROOT_IDENTITY, STARTUP_TIMEOUT, RETIRED }
    public final Stage stage;

    public FileStartupException(Stage stage, String detail, Throwable cause) {
        super("Native file service startup failed [" + stage + "]: " + bounded(detail, 6144), cause);
        this.stage = stage;
    }

    static String bounded(String value, int limit) {
        if (value == null) return "unavailable";
        return value.length() <= limit ? value : value.substring(0, limit) + " [truncated]";
    }
}
