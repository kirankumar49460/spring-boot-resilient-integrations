package com.example.resilience.provider.controller;

import com.example.resilience.provider.application.ProviderIdempotencyConflictException;
import com.example.resilience.provider.application.ProviderPaymentNotFoundException;
import com.example.resilience.provider.application.ProviderSimulationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.http.converter.HttpMessageNotReadableException;

@RestControllerAdvice
public class ProviderExceptionHandler {

    @ExceptionHandler(ProviderIdempotencyConflictException.class)
    public ProblemDetail handleIdempotencyConflict(ProviderIdempotencyConflictException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, exception.getMessage());
    }

    @ExceptionHandler(ProviderPaymentNotFoundException.class)
    public ProblemDetail handleNotFound(ProviderPaymentNotFoundException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, exception.getMessage());
    }

    @ExceptionHandler(ProviderSimulationException.class)
    public ResponseEntity<ProblemDetail> handleSimulation(ProviderSimulationException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(exception.status(), exception.getMessage());
        HttpHeaders headers = new HttpHeaders();
        if (exception.retryAfter()) {
            headers.set(HttpHeaders.RETRY_AFTER, "1");
        }
        return new ResponseEntity<>(problem, headers, exception.status());
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<ProblemDetail> handleInvalidRequest(Exception exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.BAD_REQUEST, "The provider request is invalid");
        return new ResponseEntity<>(problem, HttpStatusCode.valueOf(HttpStatus.BAD_REQUEST.value()));
    }
}
