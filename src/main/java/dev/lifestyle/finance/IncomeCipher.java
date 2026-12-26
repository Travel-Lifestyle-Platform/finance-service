package dev.lifestyle.finance;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * ADR-024: income is AES-256-GCM ciphertext in the database. The AAD binds it to one person and one field, so a value
 * copied to another row does not decrypt. Keys come from the environment as "id:base64,id:base64"; the last encrypts.
 */
@Component
class IncomeCipher {

	record Sealed(byte[] ciphertext, String keyId) {
	}

	private static final int NONCE = 12;

	private final Map<String, SecretKey> keys = new LinkedHashMap<>();

	private final String current;

	private final SecureRandom random = new SecureRandom();

	IncomeCipher(@Value("${finance.income-keys}") String config) {
		String last = null;
		for (String entry : config.split(",")) {
			if (entry.isBlank()) {
				continue;
			}
			String[] parts = entry.trim().split(":", 2);
			byte[] key = parts.length == 2 ? Base64.getDecoder().decode(parts[1]) : new byte[0];
			if (key.length != 32) {
				throw new IllegalStateException("finance.income-keys: each key is id:base64 of 32 bytes");
			}
			keys.put(parts[0], new SecretKeySpec(key, "AES"));
			last = parts[0];
		}
		this.current = last;
	}

	boolean enabled() {
		return current != null;
	}

	Sealed seal(UUID identityId, String field, String plain) {
		if (current == null) {
			throw new IllegalStateException("Income is not available: no encryption key configured.");
		}
		try {
			byte[] nonce = new byte[NONCE];
			random.nextBytes(nonce);
			Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
			cipher.init(Cipher.ENCRYPT_MODE, keys.get(current), new GCMParameterSpec(128, nonce));
			cipher.updateAAD(aad(identityId, field));
			byte[] body = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
			return new Sealed(ByteBuffer.allocate(NONCE + body.length).put(nonce).put(body).array(), current);
		}
		catch (GeneralSecurityException e) {
			throw new IllegalStateException("income encryption failed", e);
		}
	}

	String open(UUID identityId, String field, Sealed sealed) {
		SecretKey key = keys.get(sealed.keyId());
		if (key == null) {
			throw new IllegalStateException("income key " + sealed.keyId() + " is not loaded");
		}
		try {
			Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
			cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, sealed.ciphertext(), 0, NONCE));
			cipher.updateAAD(aad(identityId, field));
			byte[] plain = cipher.doFinal(sealed.ciphertext(), NONCE, sealed.ciphertext().length - NONCE);
			return new String(plain, StandardCharsets.UTF_8);
		}
		catch (GeneralSecurityException e) {
			// Wrong person, wrong field, or tampered: never show anything.
			throw new IllegalStateException("income value does not decrypt for this person");
		}
	}

	private static byte[] aad(UUID identityId, String field) {
		return (identityId + "|" + field).getBytes(StandardCharsets.UTF_8);
	}

}
