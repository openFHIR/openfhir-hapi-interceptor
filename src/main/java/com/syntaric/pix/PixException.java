package com.syntaric.pix;

/**
 * The PIX manager could not be asked, or gave no usable answer. Messages reach API clients, so they
 * never contain identifier values.
 */
public class PixException extends RuntimeException {

    public PixException(final String message) {
        super(message);
    }

    public PixException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
