# Shared fixtures

Test data that both apps read, so the iPhone and Android apps are checked against the same inputs and the same
expected results.

- Synthetic only. No real account, key, token, phone number or private content, and nothing copied from a real
  homeserver or Nexus response without replacing every identifier.
- Every fixture comes with its expected result, and with the name of at least one test on each platform that reads
  it. A fixture no test reads is deleted.
- A change here is a change to every app that reads it: run each platform's checks and say in the PR which ones ran.
- Platform-specific fakes stay with their platform (`PubkyApp/Debug/` for iOS).

Nothing is here yet. The first fixtures arrive with the first Android tests that need them.
