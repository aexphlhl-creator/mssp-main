package com.mspportal.integrationcore.service;

import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import com.mspportal.integrationcore.credential.ProviderCredentialManager;
import com.mspportal.integrationcore.enums.ProviderStatus;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.provider.BackupProvider;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Service;

import java.util.UUID;
import java.util.Optional;

@Service
public class ProviderHealthService {

    private final ProviderConnectionRepository connectionRepository;
    private final ProviderCredentialManager credentialManager;
    private final ApplicationContext applicationContext;

    public ProviderHealthService(ProviderConnectionRepository connectionRepository, 
                                 ProviderCredentialManager credentialManager,
                                 ApplicationContext applicationContext) {
        this.connectionRepository = connectionRepository;
        this.credentialManager = credentialManager;
        this.applicationContext = applicationContext;
    }

    /** The test result; reason says why it failed (null when connected) and must never carry a secret. */
    public record Health(ProviderStatus status, String reason) {}

    /** Providers throw with a message meant for the screen (no secret); returning false gives no reason. */
    public Health testConnection(UUID providerId) {
        Optional<ProviderConnection> optConn = connectionRepository.findById(providerId);
        if (optConn.isEmpty()) {
            return new Health(ProviderStatus.ERROR, "Connection not found.");
        }

        ProviderConnection conn = optConn.get();
        boolean hasCreds = credentialManager.getCredentialType(providerId).isPresent();
        
        if (!hasCreds) {
            return new Health(ProviderStatus.READY_FOR_CREDENTIALS, "No credential saved.");
        }

        if (conn.getProviderName() != null && conn.getProviderName().toLowerCase().contains("mock")) {
            return new Health(ProviderStatus.CONNECTED, null);
        }

        // Real Provider bean lookup
        String providerName = conn.getProviderName().toLowerCase();
        String beanName = providerName + 
            (conn.getProviderType() == ProviderType.BACKUP ? "BackupProvider" : 
             conn.getProviderType() == ProviderType.MONITORING ? "MonitoringProvider" : "SecurityProvider");

        if (applicationContext.containsBean(beanName)) {
            Object providerBean = applicationContext.getBean(beanName);
            try {
                if (providerBean instanceof BackupProvider bp) {
                    return passed(bp.testConnection(providerId));
                } else if (providerBean instanceof com.mspportal.integrationcore.provider.MonitoringProvider mp) {
                    return passed(mp.testConnection(providerId));
                }
            } catch (RuntimeException e) {
                return new Health(ProviderStatus.CONNECTION_FAILED, e.getMessage());
            }
            return new Health(ProviderStatus.CONNECTION_FAILED, "Testing " + conn.getProviderName() + " connections is not supported yet.");
        }

        return new Health(ProviderStatus.CONNECTION_FAILED, "No " + conn.getProviderName() + " provider is available.");
    }

    private static Health passed(boolean ok) {
        return ok ? new Health(ProviderStatus.CONNECTED, null)
                : new Health(ProviderStatus.CONNECTION_FAILED, "The provider rejected the test.");
    }
}
