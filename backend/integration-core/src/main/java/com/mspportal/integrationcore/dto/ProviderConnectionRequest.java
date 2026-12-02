package com.mspportal.integrationcore.dto;

import com.mspportal.integrationcore.enums.ProviderType;
import lombok.Data;
import java.util.List;

@Data
public class ProviderConnectionRequest {
    private ProviderType providerType;
    private String providerName;
    private String displayName;
    private String baseUrl;
    private String commvaultConnectIp; // null on edit: keep, empty: clear
    private String commvaultTrustedCertPem; // null on edit: keep, empty: clear
    private String authenticationType;
    private Boolean enabled; // left out: on in a new connection, as it is in an edit
    private List<String> capabilities;
    private String credentialSecret;
    private List<String> scopeGroupIds; // none: the connection reads no host; left out in an edit: the scope stays as it is
}
