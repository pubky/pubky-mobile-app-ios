# Shared fixtures

Test data for both apps, so the iPhone and Android apps are checked against the same inputs and the same expected
results. Nothing is here yet.

- Synthetic only. No real account, key, token, phone number or private content, and nothing copied from a real
  homeserver or Nexus response without replacing every identifier.
- A fixture enters `shared/` in a PR that makes at least one iOS test and one Android test read it. Until both
  platforms read it, it stays with the platform that uses it (`PubkyApp/Debug/` for iOS).
- Every fixture comes with its expected result and a row in the index below naming the tests that read it. A fixture
  no test reads is deleted, with its row.
- A change here is a change to every app that reads it: [`../AGENTS.md`](../AGENTS.md) says which checks to run.

| Fixture | Expected result | iOS tests | Android tests |
|---------|-----------------|-----------|---------------|
