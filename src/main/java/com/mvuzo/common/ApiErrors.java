package com.mvuzo.common;

import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

// Catches errors from every controller and turns them into a small JSON answer:
// {"error": "short_code", "message": "Sentence for a person"}
@RestControllerAdvice
public class ApiErrors {

    // Our own errors already know their status, code and message
    @ExceptionHandler(ApiException.class)
    ResponseEntity<Map<String, String>> api(ApiException e) {
        return ResponseEntity.status(e.status()).body(Map.of("error", e.code(), "message", e.getMessage()));
    }

    // A field failed a check (for example a required name was empty)
    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Map<String, String>> invalid(MethodArgumentNotValidException e) {
        // List every field that failed, such as "fullName must not be blank; hourlyRate must be positive"
        String msg = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + " " + f.getDefaultMessage())
                .collect(Collectors.joining("; "));
        return ResponseEntity.badRequest().body(Map.of("error", "invalid_request", "message", msg));
    }

    // The request couldn't be read at all: broken JSON, wrong type in the address, or a missing header
    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingRequestHeaderException.class})
    ResponseEntity<Map<String, String>> unreadable(Exception e) {
        // Name the missing header if that was the problem; otherwise give a general message
        String msg = e instanceof MissingRequestHeaderException m
                ? "Missing header " + m.getHeaderName()
                : "Request could not be read";
        return ResponseEntity.badRequest().body(Map.of("error", "invalid_request", "message", msg));
    }
}
