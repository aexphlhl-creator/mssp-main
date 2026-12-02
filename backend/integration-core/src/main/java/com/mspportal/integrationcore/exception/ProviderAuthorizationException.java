package com.mspportal.integrationcore.exception;

import com.mspportal.integrationcore.enums.AuthorizationReason;
import lombok.Getter;

@Getter
/** A refused provider-data request; the user sees its message, with the status that fits the reason. */
public class ProviderAuthorizationException extends com.mspportal.common.exception.ApiException {
    private final AuthorizationReason reason;

    public ProviderAuthorizationException(AuthorizationReason reason, String message) {
        super(statusFor(reason), message);
        this.reason = reason;
    }

    static int statusFor(AuthorizationReason reason) {
        return switch (reason) {
            case PROVIDER_MAPPING_NOT_FOUND -> 404;
            case PROVIDER_CAPABILITY_NOT_SUPPORTED -> 400;
            default -> 403; // another tenant's device, no subscription, provider or capability not in the plan
        };
    }
}
