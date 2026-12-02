package com.mspportal.integrationcore.credential;

import com.mspportal.integrationcore.entity.ProviderCredential;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import com.mspportal.integrationcore.repository.ProviderCredentialRepository;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LocalProviderCredentialManagerTest {

    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);
    private static final String OTHER_KEY = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes());

    private final ProviderCredentialRepository credentials = mock(ProviderCredentialRepository.class);
    private final ProviderConnectionRepository connections = mock(ProviderConnectionRepository.class);

    private LocalProviderCredentialManager manager(String key) {
        return new LocalProviderCredentialManager(credentials, connections, key);
    }

    @Test
    void encryptsWithFreshIvAndDecryptsBack() {
        LocalProviderCredentialManager m = manager(KEY);
        String a = m.encrypt("user:secret");
        String b = m.encrypt("user:secret");

        assertTrue(a.startsWith("enc:v1:"));
        assertFalse(a.contains("secret"));
        assertNotEquals(a, b);
        assertEquals("user:secret", m.decrypt(a));
    }

    @Test
    void legacyPlaintextStaysReadable() {
        assertEquals("plain-token", manager(KEY).decrypt("plain-token"));
    }

    /** G5: without a key secrets would be stored as given, so the backend does not start, and says what to set. */
    @Test
    void refusesToStartWithoutAKey() {
        for (String missing : new String[] {"", "   "}) {
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> manager(missing));
            assertTrue(e.getMessage().contains("MSP_CREDENTIALS_KEY") && e.getMessage().contains("openssl rand -base64 32"), e.getMessage());
        }
    }

    /** G5: a key that is not Base64 is refused with the same plain reason as one of the wrong length. */
    @Test
    void rejectsAKeyThatIsNotBase64() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> manager("not base64 !"));
        assertTrue(e.getMessage().contains("32 bytes, Base64"), e.getMessage());
    }

    @Test
    void wrongKeyFailsWithoutLeakingTheValue() {
        String sealed = manager(KEY).encrypt("top-secret");
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> manager(OTHER_KEY).decrypt(sealed));
        assertFalse(e.getMessage().contains("top-secret"));
    }

    @Test
    void rejectsKeyOfWrongLength() {
        assertThrows(IllegalStateException.class, () -> manager(Base64.getEncoder().encodeToString(new byte[16])));
    }

    @Test
    void getCredentialReturnsDecryptedCopyAndLeavesStoredRowEncrypted() {
        LocalProviderCredentialManager m = manager(KEY);
        UUID connectionId = UUID.randomUUID();
        ProviderCredential stored = new ProviderCredential();
        stored.setCredentialType("API_TOKEN");
        stored.setSecretValue(m.encrypt("abc123"));
        when(credentials.findByProviderConnectionIdNative(connectionId)).thenReturn(Optional.of(stored));

        ProviderCredential read = m.getCredential(connectionId).orElseThrow();

        assertEquals("abc123", read.getSecretValue());
        assertEquals("API_TOKEN", read.getCredentialType());
        assertNotSame(stored, read);
        assertTrue(stored.getSecretValue().startsWith("enc:v1:"));
    }

    @Test
    void credentialMetadataRemainsReadableAfterKeyChange() {
        UUID connectionId = UUID.randomUUID();
        when(credentials.findCredentialTypeByProviderConnectionIdNative(connectionId))
                .thenReturn(Optional.of("USERNAME_PASSWORD"));

        assertEquals("USERNAME_PASSWORD", manager(OTHER_KEY).getCredentialType(connectionId).orElseThrow());
        org.mockito.Mockito.verify(credentials).findCredentialTypeByProviderConnectionIdNative(connectionId);
        org.mockito.Mockito.verify(credentials, org.mockito.Mockito.never()).findByProviderConnectionIdNative(connectionId);
    }
}
