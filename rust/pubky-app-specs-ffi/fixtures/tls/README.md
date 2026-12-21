# Test TLS fixtures

Used only by the tests in `src/auth/testnet/networking.rs`, which serve a homeserver's domain endpoint as `localhost`
over HTTPS.

| File here | Upstream file | What it is |
|---|---|---|
| `ca.pem` | `ca.pem` | The test CA's certificate. |
| `localhost.pem` | `server.pem` | The `localhost` server certificate, issued by that CA. |
| `localhost.key` | `server.key` | The private key of the `localhost` certificate. |

- **Source:** the `pubky` crate, version 0.20.0, directory `src/client/test_certs/`, where the SDK uses them for its
  own tests of the same thing.
- **Changes:** none to the contents; the three files are byte-identical to the upstream ones. Only `server.pem` and
  `server.key` were renamed, to `localhost.pem` and `localhost.key`.
- **The CA's private key is not here**, so nothing can issue new certificates under this CA from this repository.
- **Nothing outside the tests trusts this CA.** Only clients built inside those tests add it, with
  `add_root_certificates_pem`; nothing else in this repository adds a root certificate. The files are compiled into the
  test binary only (`include_bytes!` in a `#[cfg(test)]` module), never into the app.
- **`localhost.key` is public test material, not a secret.** It is published in the `pubky` crate and only identifies a
  test server on loopback.

## Licence

The `pubky` 0.20.0 crate ships no licence text. Its `Cargo.toml` declares `license = "MIT"`.
