package com.xnfu.mc_dev_bridge.tool;

import com.google.gson.JsonElement;

/**
 * Structured exception mapped to a canonical error code, HTTP status code, and optional JSON details.
 */
public final class BridgeException extends RuntimeException {
    private final String code;
    private final int httpStatus;
    private final JsonElement details;

    public BridgeException(String code, int httpStatus, String message) {
        this(code, httpStatus, message, null, null);
    }

    public BridgeException(String code, int httpStatus, String message, Throwable cause) {
        this(code, httpStatus, message, null, cause);
    }

    public BridgeException(String code, int httpStatus, String message, JsonElement details) {
        this(code, httpStatus, message, details, null);
    }

    public BridgeException(String code, int httpStatus, String message, JsonElement details, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.httpStatus = httpStatus;
        this.details = details;
    }

    public String getCode() {
        return code;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    public JsonElement getDetails() {
        return details;
    }

    public static BridgeException invalidArgument(String message) {
        return new BridgeException("INVALID_ARGUMENT", 400, message);
    }

    public static BridgeException unauthorized(String message) {
        return new BridgeException("UNAUTHORIZED", 401, message);
    }

    public static BridgeException forbiddenHost(String message) {
        return new BridgeException("FORBIDDEN_HOST", 403, message);
    }

    public static BridgeException toolDisabled(String message) {
        return new BridgeException("TOOL_DISABLED", 403, message);
    }

    public static BridgeException notFound(String message) {
        return new BridgeException("NOT_FOUND", 404, message);
    }

    public static BridgeException timeout(String message) {
        return new BridgeException("TIMEOUT", 408, message);
    }

    public static BridgeException serverUnavailable(String message) {
        return new BridgeException("SERVER_UNAVAILABLE", 409, message);
    }

    public static BridgeException clientUnavailable(String message) {
        return new BridgeException("CLIENT_UNAVAILABLE", 409, message);
    }

    public static BridgeException tooManyRequests(String message) {
        return new BridgeException("TOO_MANY_REQUESTS", 429, message);
    }

    public static BridgeException internalError(String message, Throwable cause) {
        return new BridgeException("INTERNAL_ERROR", 500, message, cause);
    }
}
