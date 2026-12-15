package com.greendolphin.snowflake;

/** Failure running a metadata statement. Messages never contain credentials or the statement's data. */
public class MetadataException extends RuntimeException {
    public enum Kind { REJECTED, AUTH, SQL, CONNECTIVITY }

    private final Kind kind;

    public MetadataException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public MetadataException(Kind kind, String message) {
        this(kind, message, null);
    }

    public Kind kind() {
        return kind;
    }
}
