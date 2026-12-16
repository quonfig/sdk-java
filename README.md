# sdk-java

Java SDK for [Quonfig](https://quonfig.com) — feature flags and configuration as files in git.

## Artifacts

This repo publishes four artifacts in lock-step from a single tag.

| Artifact | Purpose |
|----------|---------|
| `com.quonfig:sdk-java` | Core SDK — config evaluation, HTTP+SSE transport, datadir loader, telemetry. |
| `com.quonfig:sdk-java-logback` | Drop-in Logback `TurboFilter` that pulls log levels from Quonfig. |
| `com.quonfig:sdk-java-log4j2` | Drop-in Log4j2 filter that pulls log levels from Quonfig. |
| `com.quonfig:sdk-java-micronaut` | Per-request `ContextSet` storage for Micronaut HTTP apps. |

Replace the version below with the latest from [Maven Central](https://central.sonatype.com/artifact/com.quonfig/sdk-java).

### Gradle (Kotlin DSL)

```kotlin
dependencies {
    implementation("com.quonfig:sdk-java:3.0.1")
    // optional, depending on which logging library you use:
    runtimeOnly("com.quonfig:sdk-java-logback:3.0.1")
    runtimeOnly("com.quonfig:sdk-java-log4j2:3.0.1")
    // optional, for Micronaut apps:
    implementation("com.quonfig:sdk-java-micronaut:3.0.1")
}
```

### Maven

```xml
<dependency>
    <groupId>com.quonfig</groupId>
    <artifactId>sdk-java</artifactId>
    <version>3.0.1</version>
</dependency>
```

## Startup and init failure

In SDK-key (delivery) mode, `new Quonfig(options)` is the init call. It blocks until the first
config loads, retrying through blips with jittered backoff, for up to `initTimeout` (default
10 s). A healthy boot returns as soon as the first config lands. If no config has loaded by
then, `onInitFailure` decides what happens:

| `onInitFailure` | At `initTimeout` |
|-----------------|------------------|
| `FAIL` (default) | Throws `QuonfigInitException`. |
| `WAIT` | Keeps blocking, with no upper bound, until a config loads. Pair it with a readiness probe. |
| `CONTINUE` | Returns with no config. Getters return your code defaults until a config loads. |

```java
Options opts = Options.builder()
    .sdkKey(System.getenv("QUONFIG_BACKEND_SDK_KEY"))
    .initTimeout(Duration.ofSeconds(10))
    .onInitFailure(OnInitFailure.FAIL) // or WAIT, CONTINUE
    .build();

try {
  Quonfig q = new Quonfig(opts);
} catch (QuonfigInitException e) {
  // e.reason() is one of:
  //   UNAUTHORIZED  every delivery leg answered 401/403/404/410
  //   TIMEOUT       the last attempt hung (every leg timed out), or none finished
  //   UNAVAILABLE   the delivery legs answered with errors (refused, DNS, 5xx, ...)
  // e.client() is a live client that keeps retrying and heals when delivery comes back.
  // Keep it, or close it:
  e.client().close();
}
```

- **Rejected SDK key.** When every delivery leg answers 401, 403, 404 or 410, `FAIL` throws (and
  `CONTINUE` returns) at once, without waiting out `initTimeout`, with reason `UNAUTHORIZED`.
  One leg alone never decides this.
- **`initTimeout` of zero or less** runs exactly one init attempt and then applies
  `onInitFailure`: `FAIL` throws, `CONTINUE` starts on code defaults, and `WAIT` keeps retrying.
  It does not mean "no deadline".
- **A caught `FAIL` leaves a live client.** `QuonfigInitException.client()` returns the client the
  constructor built. It keeps retrying in the background (with SSE and the fallback poller running)
  and becomes ready when delivery recovers. If you do not keep it, call `close()` on it, especially
  if you retry construction in a loop: every failed constructor leaves one such client.
  `QuonfigInitTimeoutException` (reason `TIMEOUT`) extends `QuonfigInitException`.
- **Getters never block on init.** Before the first config loads they return the caller's default
  with `Reason.ERROR` and `ErrorCode.PROVIDER_NOT_READY`.
- **Readiness:** `isReady()` reports whether a config has loaded, and `awaitReady(Duration)` blocks
  up to the given time for one (returns `true` once ready). `initFuture()` completes when the first
  config loads.
- **Logging:** init lines start with `[quonfig] init` and carry an `event=quonfig.init.<name>`
  SLF4J key-value (`start`, `retrying`, `waiting`, `unauthorized`, `failed`, `continue`, `wait`,
  `recovered`, `not_connected`). They name leg hosts and `HTTP <status>` only, never the SDK key,
  URL credentials or response bodies. A healthy boot logs nothing above DEBUG.

Datadir and datafile modes load synchronously and do not use `initTimeout` or `onInitFailure`.

## Typed getters

Each typed getter takes the key, your default and an optional `ContextSet`:
`getString`, `getBool`, `getLong`, `getDouble`, `getStringList`, `getDuration`, `getJson`, plus
`featureIsOn`, the `*Details` variants (value, `Reason`, `ErrorCode`) and the `*OrThrow` family.
They share one contract with every Quonfig SDK (2.2.0+):

- **A read that cannot return a value of the getter's type returns your default** (or `null` if you
  passed `null`) and logs one WARN per key per client. That covers a value of another type, a
  malformed stored or ENV_VAR value (`"twelve"` in an int config), an unset ENV_VAR and a value
  that cannot be decrypted. The WARN names the key, never the value. The `*Details` variant
  reports `Reason.ERROR`, with `ErrorCode.TYPE_MISMATCH` for a wrong-type value and `ErrorCode.PARSE_ERROR`
  (2.4.0+) for a malformed value.
- **No string coercion.** A stored string `"false"` is not a bool, `"3"` is not an int, and a
  duration config is not a string.
- **Numbers convert only when exact.** `getDouble` reads an int config (`30` -> `30.0`).
  `getLong` reads a double config only when the value is whole and within +/-(2^53-1)
  (`3.0` -> `3`); `3.9` or `1e300` is a type mismatch. Nothing is truncated.
- **`featureIsOn` never throws.** A missing key, a flag with no matching rule, a non-bool value or
  any resolution error returns `false` and logs one WARN per key.
- **`get*OrThrow` fails hard.** It throws `QuonfigKeyNotFoundException` (missing key or no matching
  rule), `QuonfigCoercionException` (a malformed value; a subclass of
  `QuonfigKeyNotFoundException`), `QuonfigEnvVarNotSetException`, `QuonfigDecryptionException` or
  `QuonfigTypeMismatchException` (a subclass of `IllegalArgumentException`). Use it for a config
  that must not silently fall back, for example a secret whose keyset may be missing:

  ```java
  String dbPassword = quonfig.getStringOrThrow("db.password"); // throws if it cannot be decrypted
  ```

## Secrets

A secret is a document in the workspace's `secrets/` directory. Each value is a `qf1:` or `qf2:`
string, encrypted to a public key of a **keyset**. `qf2` is the post-quantum format (X-Wing:
X25519 together with ML-KEM-768); `qf1` uses X25519 alone. One keyset, and one document, can hold
both. The SDK decrypts it when you read it, with a typed
string getter, exactly like any other string config:

```java
String webhookSecret = quonfig.getStringOrThrow("stripe.webhook.secret");
```

- **Keys come from the environment.** A value names its keyset, for example
  `qf1:QUONFIG_KEYSET_PROD:...`, and the SDK reads the private keys from the environment variable of
  that exact name. Keyset names match `QUONFIG_KEYSET`, `QUONFIG_KEYSET_<NAME>` (uppercase letters,
  digits and `_`-separated parts). The variable holds one or more `qf1-priv-...` or `qf2-priv-...`
  entries, in any order, separated by commas; spaces, tabs and newlines around an entry are
  ignored. During a key rotation it holds both the old and the new entry. A malformed entry of
  either format (a truncated paste, say) fails every read of that keyset. An entry of a later key
  format (`qf3-priv-...`) is skipped with one WARN that names the keyset and the entry's position,
  never its body, and the other entries are still used, so the variable can hold a future key
  before this SDK reads it. The SDK reads keysets through `Options.Builder#envLookup`, so a test can inject
  them.
- **A missing or broken keyset fails only those reads.** The client still starts and serves every
  other key. A read of an affected secret behaves like any value that cannot be decrypted: the typed
  getter returns your default and logs one WARN, the `*Details` variant reports `Reason.ERROR`, and
  `getStringOrThrow` throws `QuonfigDecryptionException`. The message starts with the value's format
  and error class (for example `qf1 keyset_missing` or `qf2 key_not_held`) and names the keyset and
  the fingerprints this runtime holds versus the one the value needs. It never contains a key, the
  ciphertext or the plaintext.
- **`secrets/` wins.** In datadir mode `secrets/` is loaded after `configs/`, `feature-flags/`,
  `segments/` and `log-levels/`, so a secret replaces a document with the same key in `configs/`.
  Over the network, entries of type `secret` are read the same way.
- **Telemetry never sees the plaintext.** Evaluation summaries report a secret with type `SECRET`
  and its value redacted (`*****` plus a short hash of the stored ciphertext).
- **qf2 needs a JDK with ML-KEM-768.** Reading a `qf2:` value needs ML-KEM-768 in the JDK. Every
  JDK from Java 24 has it (checked on Temurin 24 and 25). Some older updates have it backported:
  CI checks that Temurin 17.0.21 can read qf2 and Temurin 17.0.1 cannot, so before Java 24 it
  depends on your vendor and update. The SDK itself still runs on Java 17 and adds no
  dependency. It decides once per process, by testing the JDK's ML-KEM-768 and SHA3-256 against a
  known answer (never by comparing version numbers), whether it can read qf2. On a runtime that
  cannot, a `qf2:` value fails that one read with `qf2 unsupported_runtime`, a message that names
  what is missing and the Java version running; the client still starts, and `qf1:` values keep
  working, including on a keyset whose variable also holds a `qf2-priv-` entry (that entry is kept
  but not used). A restricted JCA provider (FIPS mode) that refuses ML-KEM-768 counts as "cannot".
- **qf1 and qf2 are the only secrets formats.** 3.0.0 removed the old `decryptWith` format completely. The
  SDK no longer looks at a `decryptWith` field: like any unknown field it is ignored, so a
  `configs/` value that still carries it is served as its stored text (the old ciphertext). Move
  old secrets to `secrets/` with the `qfg` CLI before you upgrade.
- **Minimum version.** Only sdk-java 2.5.0 and later read secrets. An older sdk-java never opens
  `secrets/` in datadir mode: a key that exists only in `secrets/` is missing, and a key that also
  has an old copy in `configs/` serves that old copy. Over the network an older SDK returns the raw
  `qf1:` string as the value. Upgrade every backend service that reads a secret before you create
  it. sdk-java 3.0.0 is the first release safe to run with a `qf2-priv-` entry in a keyset
  variable; earlier releases fail every read of that keyset. 3.0.x skips that entry and fails a
  `qf2:` value with `unsupported_version`; the first release that reads qf2 is 3.1.0. Before a
  keyset's values become qf2, every service that reads it must run sdk-java 3.1.0 or later on a JDK
  with ML-KEM-768 (Java 24 or later is the safe choice). Rolling such a service back to an older
  SDK or an older Java fails every value on that keyset.
- **Detecting the failure in code.** `QuonfigDecryptionException#errorClass()` returns the class
  (`key_not_held`, `keyset_missing`, `unsupported_runtime`, ...) for both formats.

## Untyped details read

`evaluateDetails(key)` / `evaluateDetails(key, ctx)` (2.3.0+, also on `withContext(...)`) returns
an `EvaluationDetails<Object>` with the value exactly as stored, no type check and no coercion, plus
the same `Reason`, variant and metadata as the typed `*Details` getters. `valueType()` names the
config's stored type. A duration comes back as its ISO 8601 text (`"PT90S"`, not re-normalized to
`PT1M30S`); a malformed stored value comes back raw with its success reason. A missing key returns
a `null` value with `Reason.ERROR` / `ErrorCode.FLAG_NOT_FOUND`. It never throws. It is meant for
adapters such as OpenFeature providers that do their own typing.

```java
EvaluationDetails<Object> d = quonfig.evaluateDetails("http.timeout");
if (d.valueType() == ValueType.DURATION) {
  String iso = (String) d.value(); // "PT90S"
}
```

## Dynamic log levels

Add the matching filter at startup; every logger automatically picks up Quonfig log-level configs.

```java
Quonfig q = new Quonfig(opts);
QuonfigLogbackTurboFilter.install(q);   // or QuonfigLog4j2Filter.install(q);
```

## Failover & `QUONFIG_DOMAIN`

By default the SDK derives every hostname from `QUONFIG_DOMAIN` (default `quonfig.com`):

| Role                     | URL                                     |
|--------------------------|-----------------------------------------|
| Config fetch (primary)   | `https://primary.quonfig.com`           |
| SSE stream (primary)     | `https://stream.primary.quonfig.com`    |
| Config fetch (secondary) | `https://secondary.quonfig.com`         |
| SSE stream (secondary)   | `https://stream.secondary.quonfig.com`  |
| Telemetry                | `https://telemetry.quonfig.com`         |

Set `QUONFIG_DOMAIN` (or `Options.builder().domain(...)`) to move all of them together — e.g.
`QUONFIG_DOMAIN=quonfig-staging.com`. **Automatic failover and hedging between the primary and the
secondary are on by default** — the secondary runs on separate infrastructure, and the SDK fails
over to it if the primary is unreachable and hedges to it if the primary is slow.

`apiUrls(...)` replaces the derived list wholesale. To keep automatic failover with custom URLs,
**pass both a primary and a secondary URL**:

```java
Quonfig q =
    new Quonfig(
        Options.builder()
            .sdkKey("your-sdk-key")
            .apiUrls(
                List.of(
                    "https://primary.your-proxy.example",
                    "https://secondary.your-proxy.example"))
            .build());
```

A single URL disables failover, and the SDK logs a warning at init. See
[Reliability](https://docs.quonfig.com/docs/explanations/architecture/resiliency) for the full model.

## Datadir mode: auto-reload on file changes

When you build a `Quonfig` client with `Options.builder().datadir("./path")`, configs are loaded
once from disk during construction. Opt in to `dataDirAutoReload(true)` to have the SDK watch the
directory with `java.nio.file.WatchService` and re-read the envelope whenever files change — an
editor save, a `git pull`, or a build step.

```java
import com.quonfig.sdk.Options;
import com.quonfig.sdk.Quonfig;

Options opts =
    Options.builder()
        .datadir("./workspace-data")
        .environment("development")
        .dataDirAutoReload(true) // off by default — must be opted in
        .onConfigUpdate(() -> System.out.println("Quonfig configs reloaded from disk"))
        .build();

Quonfig q = new Quonfig(opts);

// Edit a file under ./workspace-data and onConfigUpdate fires after the debounce window.

// On shutdown, close() stops the watcher thread and cancels any pending debounce.
q.close();
```

### When to enable

- Local development with the datadir checked out from git.
- Self-hosted servers that `git pull` the datadir on a schedule.
- CI / integration jobs that mutate the datadir between assertions.

### When NOT to enable

- **Read-only / immutable filesystems** (some containers, scratch images, AWS Lambda layers). Watch
  registration may fail; the SDK degrades gracefully (logs and keeps serving the envelope it loaded
  at construction) but you're paying for a no-op watcher thread.
- **Build-time-embedded workflows** where the datadir is packaged into the JAR and never changes at
  runtime — watching wastes a file descriptor and a daemon thread.
- **Production paths where reload timing matters** — you'd usually rather pin the envelope you
  shipped with and roll forward through a redeploy than have it shift under traffic.

Default is `false`; datadir mode is silent until you opt in.

### Behavior contract

- **Parse-then-swap.** If the new envelope fails to parse (truncated write, mid-`git pull` state,
  invalid JSON), the SDK logs the error and **keeps serving the previous envelope**.
  `onConfigUpdate` is _not_ fired on parse failure — only on a successful swap.
- **Debounced.** Filesystem bursts (atomic-rename editor saves, `git pull` touching dozens of files)
  coalesce into a single re-read. Default window: **200ms**. Tune via
  `dataDirAutoReloadDebounceMs(long)` if you need a different window.
- **Graceful degrade.** If `WatchService` registration fails (read-only fs, immutable container,
  too-many-open-files), the SDK logs and continues without watching — the `Quonfig` constructor
  does **not** throw.
- **Symlinks.** The watcher resolves the datadir to its real path at start (`Path.toRealPath()`).
  Editing the file the symlink points at _is_ detected; atomic flips that retarget the link itself
  are **not**.
- **Shutdown.** `Quonfig.close()` stops the watcher, cancels any pending debounce, and joins the
  watcher daemon thread (2s grace). The watcher lifecycle is tied to the client — no separate
  handle to manage.

### macOS caveat

The JDK ships a polling `WatchService` on macOS rather than a native FSEvents/kqueue
implementation. Even with the `HIGH` sensitivity modifier the SDK already requests, detection
latency is **~2 seconds** on macOS. On Linux (`inotify`) and Windows (`ReadDirectoryChangesW`)
events arrive in well under 100ms. This is a JDK platform behavior, not something the SDK can tune
away — if you need sub-second reaction on macOS, prefer triggering reloads via your build tool or
file-watching script rather than relying on `WatchService`.

### Tuning the debounce window

```java
Options.builder()
    .datadir("./workspace-data")
    .dataDirAutoReload(true)
    .dataDirAutoReloadDebounceMs(1000) // wait a full second after the last event
    .build();
```

The default (200ms) is tuned for interactive editing. Raise it if you have a noisy producer
(continuously regenerating files) and you'd rather see one reload per second than per save.

See the [open-source / local how-to](https://docs.quonfig.com/docs/how-tos/open-source-local) for
the cross-SDK story (sdk-node, sdk-go, sdk-ruby, sdk-python, sdk-java).

## Health primitives

`Quonfig.lastSuccessfulRefresh()` returns the wall-clock time of the most recent installed
envelope (any source). `Quonfig.connectionState()` returns one of `CONNECTED`, `DISCONNECTED`,
`FALLING_BACK`, or `INITIALIZING`.

> Do not wire `lastSuccessfulRefresh()` or `connectionState()` directly into a Kubernetes liveness probe. These signals are diagnostic, not pass/fail. A liveness probe based on SDK freshness will amplify transient network blips into restart cascades.

## Dev context from `qfg login` (on by default)

On a machine where someone ran `qfg login`, the SDK reads the signed-in email from
`~/.quonfig/tokens.json` (`tokens-<domain>.json` for a non-production `QUONFIG_DOMAIN`) and adds it
to every evaluation as the `quonfig-user.email` context, so rules can target it and it reaches
telemetry example contexts. Customer contexts with the same name win. Turn it off with the
`enableQuonfigUserContext(false)` builder option or `QUONFIG_DEV_CONTEXT=false` (the option wins
over the env var). Production servers normally have no tokens file, so nothing is added there.

## Telemetry

The SDK sends usage telemetry to `telemetryUrl` so the Quonfig dashboard can show which flags and
configs are evaluated and with what contexts. Telemetry never affects flag evaluation: every failure
below is contained in the background reporter.

**What is sent.** Evaluation summaries (per flag/config: counts per rule and value), context shapes
(context field names and types), example contexts (up to one per context key per hour) and failover
counters. Opt out with `collectEvaluationSummaries(false)` and
`contextUploadMode(ContextUploadMode.SHAPES_ONLY)` (no example contexts) or `ContextUploadMode.NONE`
(no context data), or turn it all off with `disableTelemetry(true)`.

**How it is sent.**

- One POST every `telemetryFlushInterval` (60s), with at most one POST in flight. A tick that fires
  while a POST is still out is skipped and its data rolls into the next window.
- Each POST has an overall deadline of `telemetryTimeout` (15s) and a connect/TLS timeout of
  `telemetryConnectTimeout` (5s).
- When a POST fails (timeout, network error, 408, 429 or 5xx), the serialized batch is kept
  byte-for-byte and resent unchanged, never merged with newer data, so the server can recognize a
  resend of a batch that did land. Up to `telemetryMaxRetainedBatches` (5) batches /
  `telemetryMaxRetainedBytes` (2MB) are kept for up to `telemetryMaxRetainedAge` (5 minutes);
  beyond that the oldest is dropped, and a single batch larger than the byte cap is sent once and
  never kept. Resends happen no sooner than 30s after a failure and after any `Retry-After`
  (honored up to 10 minutes), oldest first, then the current window.
- A 401, 403 or 404 means the SDK key or `telemetryUrl` is wrong: the SDK logs one error and
  disables telemetry for the rest of the process. Any other 4xx drops that one batch with an error
  (the server rejected the payload) and telemetry continues.

**Logging** (through SLF4J, or the `logger(...)` you pass). A failed POST logs at DEBUG only. The
first batch actually dropped logs one WARN with the last POST result and queue depth; further drops
log at DEBUG with a summary WARN at most every 10 minutes; the first success after failures logs one
INFO line.

**`flush()` and `close()`.** `flush()` sends the current window now and waits for the POST (useful
in serverless handlers); after a failure it respects the 30s floor and `Retry-After`, and it does
not throw. `close()` sends the current window once with a 5s deadline, does not resend kept
batches, and leaves no telemetry thread running.

**Memory.** Everything is bounded: at most 10,000 evaluation-summary keys, 10,000 context-shape
fields and 10,000 example contexts per window (`telemetryMaxEvaluationSummaries`,
`telemetryMaxContextShapeFields`, `telemetryMaxExampleContexts`; keys already seen keep counting at
the cap), a 100,000-entry example-context rate-limit map, and the 2MB retained queue.

```java
Options opts = Options.builder()
    .sdkKey(System.getenv("QUONFIG_BACKEND_SDK_KEY"))
    .telemetryFlushInterval(Duration.ofSeconds(60))   // default
    .telemetryTimeout(Duration.ofSeconds(15))         // default
    .telemetryConnectTimeout(Duration.ofSeconds(5))   // default
    .telemetryMaxRetainedBatches(5)                   // default
    .telemetryMaxRetainedBytes(2L * 1024 * 1024)      // default
    .telemetryMaxRetainedAge(Duration.ofMinutes(5))   // default
    .build();
```

## Requirements

- Java 17 or later

## License

Apache License 2.0
