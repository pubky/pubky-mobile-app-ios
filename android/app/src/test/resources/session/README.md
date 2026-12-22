# Session record fixtures

Encrypted record files as version 1 of the app writes them, in hex: `session-v1.hex` and `pending-flow-v1.hex`. Every
value in them is invented. They were made with Python's `cryptography`, not with the app's code: AES-256 key
`00 01 … 1f`, key ID `a0 … af`, IV `c0 … cb`; `EncryptedRecordFileTest` holds the records inside.

A build must go on reading them. If a change to the format breaks their tests, add a new layout beside this one instead
of replacing these files, or users lose their sessions.
