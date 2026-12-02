package com.mspportal.integrationcore.credential;

import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.entity.ProviderCredential;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import com.mspportal.integrationcore.repository.ProviderCredentialRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/**
 * Stores provider secrets encrypted with AES-256-GCM under msp.credentials.key (env MSP_CREDENTIALS_KEY, 32 random bytes
 * in Base64), which the backend needs to start, as it needs its JWT secret. Rows written before encryption stay readable.
 */
@Service
public class LocalProviderCredentialManager implements ProviderCredentialManager {

    private static final String PREFIX = "enc:v1:";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final ProviderCredentialRepository credentialRepository;
    private final ProviderConnectionRepository connectionRepository;
    private final SecretKey key;
    private final SecureRandom random = new SecureRandom();

    public LocalProviderCredentialManager(ProviderCredentialRepository credentialRepository,
                                          ProviderConnectionRepository connectionRepository,
                                          @Value("${msp.credentials.key:}") String base64Key) {
        this.credentialRepository = credentialRepository;
        this.connectionRepository = connectionRepository;
        if (base64Key.isBlank()) { // without it every provider secret would be stored as typed
            throw new IllegalStateException("Set the MSP_CREDENTIALS_KEY environment variable to 32 random bytes in Base64,"
                    + " for example the output of: openssl rand -base64 32. Provider credentials are encrypted with it;"
                    + " keep it, as credentials saved under one key cannot be read with another.");
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(base64Key.trim());
        } catch (IllegalArgumentException e) {
            raw = new byte[0]; // reported below; the decoder's message could quote the key
        }
        if (raw.length != 32) {
            throw new IllegalStateException("msp.credentials.key must be 32 bytes, Base64 encoded");
        }
        this.key = new SecretKeySpec(raw, "AES");
    }

    /** Returns a detached copy holding the decrypted secret, so plaintext can never be flushed back to the table. */
    @Override
    public Optional<ProviderCredential> getCredential(UUID providerConnectionId) {
        // Use native query to bypass Hibernate @TenantId filter.
        // ProviderConnection is already tenant-scoped, so this lookup is safe.
        // The standard JPA findByProviderConnectionId() adds WHERE tenant_id = ? which
        // may not match the active TenantContext when called from provider clients (e.g. ZabbixClient).
        return credentialRepository.findByProviderConnectionIdNative(providerConnectionId).map(stored -> {
            ProviderCredential copy = new ProviderCredential();
            copy.setId(stored.getId());
            copy.setTenantId(stored.getTenantId());
            copy.setProviderConnection(stored.getProviderConnection());
            copy.setCredentialType(stored.getCredentialType());
            copy.setSecretValue(decrypt(stored.getSecretValue()));
            return copy;
        });
    }

    @Override
    public Optional<String> getCredentialType(UUID providerConnectionId) {
        return credentialRepository.findCredentialTypeByProviderConnectionIdNative(providerConnectionId);
    }

    @Override
    public void saveCredential(UUID providerConnectionId, String credentialType, String secretValue) {
        Optional<ProviderConnection> connectionOpt = connectionRepository.findById(providerConnectionId);
        if (connectionOpt.isPresent()) {
            ProviderCredential credential = credentialRepository.findByProviderConnectionId(providerConnectionId)
                    .orElseGet(ProviderCredential::new);
            credential.setProviderConnection(connectionOpt.get());
            credential.setCredentialType(credentialType);
            credential.setSecretValue(encrypt(secretValue));
            credentialRepository.save(credential);
        }
    }

    @Override
    @Transactional // a derived delete needs a transaction
    public void deleteCredential(UUID providerConnectionId) {
        credentialRepository.deleteByProviderConnectionId(providerConnectionId);
    }

    String encrypt(String plaintext) {
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return PREFIX + Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not encrypt provider credential", e);
        }
    }

    String decrypt(String stored) {
        if (stored == null || !stored.startsWith(PREFIX)) {
            return stored; // written before encryption was configured
        }
        try {
            byte[] data = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, data, 0, IV_BYTES));
            return new String(cipher.doFinal(data, IV_BYTES, data.length - IV_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            // no detail: the message must not help anyone guess the key or reveal the value
            throw new IllegalStateException("Provider credential could not be decrypted (wrong msp.credentials.key?)");
        }
    }
}
