package net.wigle.wigleandroid.model.api;

import androidx.annotation.Keep;

/**
 * Generic WiGLE API success/message response
 */
@Keep
public class MessageResponse {
    private boolean success;
    private String message;

    public boolean isSuccess() {
        return success;
    }

    public String getMessage() {
        return message;
    }
}
