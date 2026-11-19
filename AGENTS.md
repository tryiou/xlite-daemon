# AGENTS.md

## Project

Java 21 / Maven project. User-facing behaviour is documented in the README and
[docs/USER_GUIDE.md](docs/USER_GUIDE.md); this file covers architecture,
commands, gates, style, and conventions.

## Architecture invariants

- **Discovery is the only provider path.** Service nodes are learned from
  signed P2P `snlp`/`snp`/`snr` pings; the advertised host and port form the
  HTTP provider base URL. Chain data comes from `/xr/<TICKER>/…` and the index
  from `/xrs/adapter` on that same service node. There is no base URL setting.
  `--addnode` adds P2P peers and `--noseed` suppresses the built-in seed list.
- **Provider pool per coin.** Every discovered endpoint is probed through
  `/xrs/adapter` (`server.features` for the coin's identity, then the tip). A
  provider serves history, unspents, transactions, blocks and the tip when its
  probe is ready, its genesis matches the one the providers agree on, and its
  index tip is within six blocks of the highest reported. Reads rotate across
  every serving provider, so no node is singled out. A probe runs only when a
  reader needs a provider and none is serving; a failed read moves the call to
  the next provider and asks the failed one to re-probe, so one timeout never
  takes a provider out of service and an idle wallet sends nothing. A provider
  that refuses a call for exceeding its rate limit stays out until the window it
  named resets. A broadcast goes to the one provider the rotation picked. Genesis
  is agreed by quorum; a weak or unverified set is served and reported, never
  hidden.
- **XRouter is the chain-data path.** The wallet reads and writes chain data
  through the service node's HTTP `/xr` routes and reads the index through
  `/xrs/adapter`; there is no WebSocket and no ElectrumX transport. An XRouter
  endpoint reached over the node's own P2P connection is an opt-in second
  transport (`--xcloud-p2p`). The adapter is a protocol bridge: the daemon
  speaks stock ElectrumX verbs and the adapter adds the coin's session. History
  is read through, not polled on a timer — a read serves the current snapshot and
  asks for one coalesced pass, which reads the index tip first and stops when it
  has not moved. The Blocknet P2P layer discovers service nodes; the
  XRouter-over-p2p client layer (`net/xrouter`) is the transport being brought
  up, so its code is live, not dormant. Its packet carries the protocol version
  the peer published in its ping, and only a peer that published version 51 is
  sent one; the config handshake waits for that ping.
- **No local chain.** SPV/p2p chain startup is not part of the wallet path. Do
  not reintroduce a block store as a data source.
- **Local startup.** Wallets and listeners come up without waiting for the
  provider. The master endpoint starts after the coin-init pass or its timeout.
- **Readiness is per method.** `isInstanceRunning()` reflects whether the
  provider pool can serve the coin right now. Wallet-local methods always answer;
  chain-data methods are gated while no provider can serve. History is reported
  separately, and `historystatus` is local, so it answers while the provider is
  down — which is why it is also what asks for a pass, and how a caller drives
  recovery.
- **Recovery is autonomous.** A pass that finds no ready provider probes and
  keeps a retry pending, so the engine recovers when the provider returns without
  a reader or a restart. The retry backs off with jitter and never waits less
  than the server's `Retry-After`. There is no terminal "not served" state.

## Contributor commands

Prerequisites and the public build commands are in the README. Contributor-only
commands:

```sh
./mvnw compile -q
./mvnw test -Dtest=KeyHandlerTest
./mvnw test -Dtest=KeyHandlerTest#testGetBaseSeedRoundTrip
./mvnw -Prewrite process-classes  # opt-in OpenRewrite
./mvnw spotless:apply
```

## Gates

| Tool | Binding | Rule |
|---|---|---|
| Spotless | process-sources | google-java-format AOSP |
| Checkstyle | validate | semantic rules, severity error |
| Error Prone | compile | every finding fails the build |
| maven-dependency-plugin | process-classes | `analyze` fails on an unused declaration or an undeclared use |
| SpotBugs | process-classes | Max effort, Medium threshold, fail on error |
| JUnit 5 | test | all tests |

`./mvnw test` fails on formatting, Checkstyle, any compiler warning, dependency
drift, SpotBugs, or test failures. `-Werror` is on, so `src/main` and `src/test`
are held to the same standard: there is no per-check demotion list, and a check
that is enabled by default fails the build rather than advising. `SystemConsoleNull`
is the one check switched off, because it is only true from JDK 22 onward and
this project compiles with release 21.

Checkstyle rules not visible from the code — the ones a reviewer used to have to
remember — are `noPrintStackTrace`, `noSystemOutOutsideConsole`,
`loggerIsGlobal` and `noUnderscoreOutsideTests`. Each has a suppression next to
it in `config/checkstyle/checkstyle.xml` naming the files it covers.

Dead code is part of the compile gate: `UnusedMethod`, `UnusedVariable`,
`UnusedNestedClass`, `UnusedException` and `UnnecessaryAssignment` are enabled
explicitly, because Error Prone ships them off rather than merely quiet.

The two SLF4J artifacts are the only named exception in the dependency gate.
They are declared for the runtime, not for this module's bytecode: bitcoinj
binds a logger through `LoggerFactory`, and the shade plugin deliberately keeps
`slf4j-api` out of the fat jar.

## Style

- Spotless owns layout: 4-space indent, 100 columns, import order, trailing
  whitespace, final newline. Do not hand-format.
- Checkstyle owns what a formatter cannot see: braces, naming, banned imports,
  file shape, class structure, and method size.
- Method limits: cyclomatic complexity 10, nesting depth 4, 4 parameters,
  25 executable statements, 100 lines. Constructors are exempt from the
  parameter limit.
- No wildcard imports; no `sun` or `com.sun` imports.
- One top-level class per file, named after the file. Utility classes are final
  with a private constructor.
- Braces on every control-flow body.
- Logger pattern:
  `LogManager.getLogManager().getLogger(Logger.GLOBAL_LOGGER_NAME)`, held in
  `private static final` fields. Prefix messages with `[security]`, `[wallet]`,
  `[discovery-<TICKER>]`, etc.
- Avoid `@SuppressWarnings`; fix the code, or document the exception in the
  SpotBugs filter.
- Crypto: clear sensitive arrays with `Arrays.fill`, call
  `PBEKeySpec.clearPassword()`, use `char[]` for passphrases, `SecureRandom`
  for randomness, and `StandardCharsets.UTF_8` for byte conversion.
- Never call `printStackTrace()`; log with a level and the exception message.

## Layout

```
src/main/java/io/xlite/daemon/app/
  App.java        entry point
  Version.java
  coinconfig/     BCF metadata, cache, parameter adapter
  console/        CLI flags and interactive menu
  crypto/         KeyHandler
  net/            CoinInstance, CoinTicker, protocols, xrouter
  net/api/        JSON-RPC servers (master, per-coin, HTTP client)
  net/discovery/  P2P service-node discovery, signed pings, provider endpoints
  net/xcloud/     provider pool, probes, provider session, history engine
  util/           config, logging, ports, discovery, helpers
  wallet/         WalletHelper
```

Tests mirror these packages under `src/test/java/io/xlite/daemon/app/`; shared
fixtures live in `testing/`.

## Dependencies

| Library | Version | Use |
|---|---|---|
| bitcoinj-core | 0.15.10 | keys, addresses, transactions |
| Gson | 2.13.2 | JSON |
| Netty | 4.2.7.Final | HTTP servers and the HTTP client |
| Guava | 28.2-android | collections and utilities |
| Orchid | 1.2.1 | Base64 and Hex |
| slf4j-api / slf4j-nop | 1.7.36 | runtime binding bitcoinj loads reflectively |
| org.json | 20250517 | config files |
| java-dotenv | 5.2.2 | `.env` |
| JUnit Jupiter | 5.11.3 | tests |
| Mockito | 5.15.2 | tests |

## Tests

- Test classes use the `Test` suffix; shared fixtures live in
  `io.xlite.daemon.app.testing`.
- Use `@TempDir`; never point tests at a real data directory.
- `ConfigHelper.setConfigDir("")` restores the platform default. Do not enable
  JUnit parallel execution: the config root is mutable static state.
- Tests do not start discovery. A coin that finds no discovered provider waits
  for one instead of dialling a fixed host, so the suite stays off the network.
- A socket listener that must hold or probe a port uses
  `testing.Loopback.V4` / `Loopback.socket(port)`, not `127.0.0.1` or
  `InetAddress.getLoopbackAddress()`: the former is what the daemon resolves,
  and the latter can return `::1`, which leaves the IPv4 port free.
- Surefire attaches the ByteBuddy agent required by Mockito.

## Gotchas

- `-Prewrite` mutates sources; review `git diff` after running it.
- `target/checkstyle-cachefile` can replay old findings; delete it when
  comparing rulesets.
- Native builds default to `-march=compatibility`; do not set `native`.
- Commit subjects use `type(scope): description`.
