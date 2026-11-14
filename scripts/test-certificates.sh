#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
umask 077
mkdir -p target/test-certs
cd target/test-certs

# Short-lived, throwaway test identities, never production credentials.
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj '/CN=Enois Test CA' \
    -keyout ca.key -out ca.pem >/dev/null 2>&1
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj '/CN=Untrusted Test CA' \
    -keyout rogue-ca.key -out rogue-ca.pem >/dev/null 2>&1
printf 'subjectAltName=DNS:localhost,IP:127.0.0.1\nextendedKeyUsage=serverAuth\n' > server.ext
printf 'extendedKeyUsage=clientAuth\n' > client.ext
for identity in server client rogue; do
    openssl req -newkey rsa:2048 -nodes -subj "/CN=$identity" \
        -keyout "$identity.key" -out "$identity.csr" >/dev/null 2>&1
    ca=ca
    extension=client
    if [[ "$identity" == server ]]; then extension=server; fi
    if [[ "$identity" == rogue ]]; then ca=rogue-ca; fi
    openssl x509 -req -days 1 -in "$identity.csr" -CA "$ca.pem" -CAkey "$ca.key" \
        -CAcreateserial -extfile "$extension.ext" -out "$identity.pem" >/dev/null 2>&1
done
