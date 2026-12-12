package com.mvuzo.common;

import org.springframework.http.HttpStatus;

// An error we want to show the user: it carries the HTTP status, a short code and a readable message.
// ApiErrors turns it into the JSON answer the browser receives.
public class ApiException extends RuntimeException {
    // The HTTP status to answer with, such as 404 Not Found
    private final HttpStatus status;
    // A short code programs can check, such as "not_found"
    private final String code;

    public ApiException(HttpStatus status, String code, String message) {
        // The message is the sentence a person reads
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() { return status; }

    public String code() { return code; }

    // Shortcuts for the errors we use most

    // 404: the thing asked for doesn't exist
    public static ApiException notFound(String what) {
        return new ApiException(HttpStatus.NOT_FOUND, "not_found", what + " not found");
    }

    // 409: the request clashes with the current state (for example, already paid)
    public static ApiException conflict(String code, String message) {
        return new ApiException(HttpStatus.CONFLICT, code, message);
    }

    // 422: the request makes sense but breaks a rule (for example, more than you can take)
    public static ApiException unprocessable(String code, String message) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, code, message);
    }

    // 400: the request itself is wrong (for example, a badly written date)
    public static ApiException badRequest(String code, String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, message);
    }
}
