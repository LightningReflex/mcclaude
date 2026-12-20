"""
AES-256-GCM encryption/decryption for McClaude E2E encryption.

HKDF uses the original UTF-8 token. The relay identifier is never an encryption key.
Format: raw IV[12] + ciphertext + tag[16]

Compatible with the Java implementation in the MC plugin.
"""

from __future__ import annotations

import os

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

IV_LENGTH = 12  # bytes


def derive_key(token: str) -> bytes:
    """Derive a 256-bit AES key from the raw token."""
    return HKDF(
        algorithm=hashes.SHA256(), length=32, salt=None,
        info=b"mcclaude/rpc/aes-256-gcm/v2",
    ).derive(token.encode("utf-8"))


def encrypt_raw(token: str, plaintext: bytes) -> bytes:
    """Encrypt bytes and return raw IV + ciphertext + tag."""
    key = derive_key(token)
    iv = os.urandom(IV_LENGTH)
    cipher = AESGCM(key)
    encrypted = cipher.encrypt(iv, plaintext, None)
    return iv + encrypted


def decrypt_raw(token: str, data: bytes) -> bytes:
    """Decrypt raw IV + ciphertext + tag and return plaintext bytes."""
    key = derive_key(token)
    iv = data[:IV_LENGTH]
    encrypted = data[IV_LENGTH:]
    cipher = AESGCM(key)
    return cipher.decrypt(iv, encrypted, None)
