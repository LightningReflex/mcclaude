"""Cross-language frame compatibility for the drive client."""

import base64
import hashlib
import unittest

from cryptography.exceptions import InvalidTag

import client_test_env
from api import McclaudeAPI
from crypto import decrypt_raw, derive_key, encrypt_raw


class RpcCryptoTest(unittest.TestCase):
    token = "mcclaude-interop-☃"
    frame = base64.b64decode("AAECAwQFBgcICQoL7KIlZULQpksbAyMYH+fizpm5+twEdLFY")

    def test_identifier_unchanged_and_distinct_from_rpc_key(self):
        client = McclaudeAPI("http://localhost", self.token)
        self.addCleanup(client.session.close)
        identifier = client.session.headers["X-Token-Hash"]
        self.assertEqual(identifier, hashlib.sha256(self.token.encode()).hexdigest())
        self.assertNotEqual(identifier, derive_key(self.token).hex())

    def test_v2_frame_and_binary_round_trip(self):
        self.assertEqual(decrypt_raw(self.token, self.frame), b"RPC test")
        message = bytes(range(256))
        self.assertEqual(decrypt_raw(self.token, encrypt_raw(self.token, message)), message)

    def test_rejects_modified_frames(self):
        modified = bytearray(self.frame)
        modified[-1] ^= 1
        with self.assertRaises(InvalidTag):
            decrypt_raw(self.token, bytes(modified))
