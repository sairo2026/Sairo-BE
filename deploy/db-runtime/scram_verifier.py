import base64
import hashlib
import hmac
import os
import sys

ITERATIONS = 4096


def encode(value):
    return base64.b64encode(value).decode("ascii")


def main():
    password = os.environ.get("SAIRO_SCRAM_PASSWORD", "")
    if not password:
        sys.exit("SAIRO_SCRAM_PASSWORD is required")
    salt = os.urandom(16)
    salted = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, ITERATIONS)
    client_key = hmac.new(salted, b"Client Key", hashlib.sha256).digest()
    stored_key = hashlib.sha256(client_key).digest()
    server_key = hmac.new(salted, b"Server Key", hashlib.sha256).digest()
    print(f"SCRAM-SHA-256${ITERATIONS}:{encode(salt)}${encode(stored_key)}:{encode(server_key)}")


if __name__ == "__main__":
    main()
