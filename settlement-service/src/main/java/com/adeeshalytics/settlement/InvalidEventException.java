package com.adeeshalytics.settlement;

/** The message itself is wrong, so trying it again cannot help. */
class InvalidEventException extends RuntimeException {
    InvalidEventException(String message, Throwable cause) { super(message, cause); }
}
