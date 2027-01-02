# Lucee Extension Debugger

[![Maven Central - Extension](https://img.shields.io/maven-central/v/org.lucee/debugger-extension?label=extension)](https://central.sonatype.com/artifact/org.lucee/debugger-extension)
[![Maven Central - Agent](https://img.shields.io/maven-central/v/org.lucee/debugger-agent?label=agent)](https://central.sonatype.com/artifact/org.lucee/debugger-agent)

A step debugger for Lucee CFML (extension for 7.1.0.136+, agent for older versions), based on the [luceedebug](https://github.com/softwareCobbler/luceedebug) project by David Rogers.

**[Documentation on docs.lucee.org](https://docs.lucee.org/recipes/step-debugger.html)**

![misc. features of a debug session indicating that luceedebug is a step debugger for Lucee.](assets/whatisit.png)

## How It Works

The Extension Debugger lets you set breakpoints in CFML code and step through execution. It works by inserting debug hooks into Lucee's compiled bytecode - when execution hits a breakpoint, the debugger pauses and lets you inspect variables, evaluate expressions, and step through code.

There are two ways to run it, depending on your Lucee version:

| | Lucee Extension | Java Agent |
|---|---|---|
| **Lucee version** | 7.1.0.136+ | Any |
| **Setup** | Install extension, set env vars | JVM startup flags |
| **JDK required** | No (JRE works) | Yes |
| **How it hooks in** | Built into Lucee | JDWP + bytecode instrumentation |

See [How It Works (Technical Details)](#how-it-works-technical-details) for more on the differences.

### Lucee Extension (Recommended, Lucee 7.1.0.136+)

The simplest and most efficient way to use the debugger. No JVM configuration required, and significantly lower overhead than the agent approach:

- **Minimal overhead** when debugger not attached (hooks are JIT-compiled away)
- **No runtime instrumentation** - debug hooks are part of Lucee's bytecode generation, not re-instrumented at runtime
- **Works on JRE** - no JDK required
- **More features** - see [DAP Capabilities](#dap-capabilities) for extension-only features

**Setup:**

1. Install the extension via Lucee Admin, using `LUCEE_EXTENSIONS=org.lucee:debugger-extension:3.0.0.8`, or deploy the [`.lex` file](https://central.sonatype.com/artifact/org.lucee/debugger-extension) to your extensions folder
2. Set environment variables:

   ```bash
   LUCEE_DAP_SECRET=your-secret-here
   LUCEE_DAP_PORT=10000
   ```

3. Restart Lucee
4. Connect your VS Code debugger (see [VS Code](#vs-code))

**Environment Variables:**

| Variable | Required | Description |
|----------|:--------:|-------------|
| `LUCEE_DAP_SECRET` | ✓ | Authentication secret (must match client config) |
| `LUCEE_DAP_PORT` | | Port for DAP server (default: 10000) |
| `LUCEE_DAP_HOST` | | Bind address for DAP server (default: localhost, use `0.0.0.0` for Docker) |
| `LUCEE_DAP_BREAKPOINT` | | Set to `false` to disable breakpoint instrumentation |
| `LUCEE_DEBUGGER_DEBUG` | | Set to `true` to enable verbose debug logging to the console |

Setting `LUCEE_DAP_BREAKPOINT=false` disables breakpoint support but keeps the DAP server running. This is useful if you only want console output streaming without the instrumentation overhead.

### Java Agent (Legacy)

For older Lucee versions or environments where the Lucee extension isn't suitable, you can run the debugger as a Java agent. This requires JVM startup configuration.

See [JAVA_AGENT.md](JAVA_AGENT.md) for detailed setup instructions.

## IDE Integration

The Extension Debugger implements the [Debug Adapter Protocol (DAP)](https://microsoft.github.io/debug-adapter-protocol/), so it can work with any IDE that supports DAP. Currently we provide a VS Code extension, but the DAP server can be used with other editors.

### VS Code

The VS Code [luceedebug](https://marketplace.visualstudio.com/items?itemName=DavidRogers.luceedebug) extension is available on the VS Code Marketplace. Search for `luceedebug` in the extensions pane.

Add a debug configuration to your `.vscode/launch.json`:

```json5
{
    "type": "cfml",
    "request": "attach",
    "name": "Lucee Debugger",
    "hostName": "localhost",
    "port": 10000,
    "secret": "your-secret-here"
}
```

### VS Code Options

| Option | Description |
|--------|-------------|
| `pathTransforms` | Map IDE paths to server paths (see [Path Transforms](#path-transforms)) |
| `pathSeparator` | Path normalization: `auto` (default), `none`, `posix`, `windows` |
| `logColor` | Enable ANSI colors in debug log output (default: true) |

### DAP Options

These options control how the debug adapter behaves. They apply regardless of which IDE you're using.

| Option | Description |
| ------ | ----------- |
| `hostName` | DAP server host (default: localhost) |
| `port` | DAP server port (must match `LUCEE_DAP_PORT`) |
| `secret` | Authentication secret (must match `LUCEE_DAP_SECRET`, required for extension mode) |
| `logLevel` | Log verbosity: `error`, `info`, `debug`, `trace` (default: info) |
| `consoleOutput` | Stream console output to debug console (extension mode only, default: true) |
| `evaluation` | Enable expression evaluation in console/watch/hover (default: true) |
| `logExceptions` | Log exception stacktraces to the debug console (default: true) |

### DAP Capabilities

| Feature | Extension | Agent |
|---------|:---------:|:-----:|
| Line breakpoints | ✓ | ✓ |
| Conditional breakpoints | ✓ | ✓ |
| Function breakpoints | ✓ | ✗ |
| Exception breakpoints | ✓ | ✗ |
| Step in/out/over | ✓ | ✓ |
| Variable inspection | ✓ | ✓ |
| Set variable value | ✓ | ✗ |
| Watch expressions | ✓ | ✓ |
| Debug console evaluation | ✓ | ✓ |
| Hover evaluation | ✓ | ✓ |
| Completions (autocomplete) | ✓ | ✗ |
| Console output streaming | ✓ | ✗ |
| Breakpoint locations | ✓ | ✗ |
| Exception info | ✓ | ✗ |

### Native Profiling (On Demand)

Authenticated external DAP clients can collect profiles on Lucee 7.1+ in native extension mode. Agent mode returns an explicit unsupported error. Profiling is not shown in the bundled VS Code UI.

The client uses these custom DAP requests:

| Request | Arguments | Result |
|---------|-----------|--------|
| `lucee/profileStart` | `{}` | `{ "captureId": "..." }` |
| `lucee/profileSnapshot` | `{ "captureId": "...", "correlationId": "..." }` | `{}` and one `lucee/profile` event |
| `lucee/profileStop` | `{ "captureId": "..." }` | `{}`; clears the capture |

The `lucee/profile` event body contains `captureId`, the supplied `correlationId`, `requests`, and `evictedRequests`. The DAP handler does not expose the incoming request sequence, so clients provide a unique correlation ID with each snapshot request. Snapshots are non-destructive; no profile event or SQL text is sent until the client requests a snapshot.

Each completed request record contains `requestId`, `threadId`, `lines`, and `queries`. A line record contains `source.path`, `startLine`, `endLine`, `count`, and inclusive `durationNanos`; it describes a matched Lucee execution span and source range, not an exact timing for every individual source statement. A query record contains `source.path`, `line`, `durationNanos`, and `sql`; unavailable locations are `null` rather than inferred. Durations are nonnegative nanoseconds. Both paths use the configured `pathTransforms`.

Only requests begun after capture starts are included. The collector retains at most 100 completed requests and reports the number evicted in `evictedRequests`; each request is also bounded to 1,000 line records and 50 query records, and SQL text is truncated to 4,096 characters with `queriesTruncated` set. `linesTruncated` reports line-record truncation. Captured SQL is kept in memory only, is never written to debugger logs, and may contain sensitive application values. Stop, DAP disconnect, and extension shutdown clear retained and in-flight profile data.

The collector temporarily delegates Lucee's default `DebuggerExecutionLog` and restores it when the session ends. If the current logger or query APIs cannot be safely verified, profiling start fails rather than replacing a custom logger or changing global debugging settings unsafely. If Lucee's per-request query data cannot be copied before release, the capture fails and a snapshot returns a DAP error without emitting an event.

**Operational warning:** Native DAP attach may persist the profiler as the server-wide execution log and reload Lucee's configuration, which can trigger template recompilation across the server. Before changing that setting, the extension writes a recovery record named `.luceedebug-execution-log-recovery.properties` in Lucee's configuration directory; it contains the previous default logger and the persisted enabled state, not captured SQL. On startup, before checking whether the DAP server is enabled, the extension detects this record and restores the saved setting if the active logger still matches the profiler. The record is removed only after the restored logger is verified. Normal capture stop does not change the execution-log setting; disconnect and extension shutdown attempt restoration as before.

If the execution log was changed independently while profiling was active, startup leaves that current configuration untouched and retains the recovery record rather than overwriting the administrator's change. A corrupt or inaccessible record also fails closed and leaves the profiler installation in place; check the debugger log, review the record and current execution-log configuration, and restore the intended logger/enabled state through Lucee's configuration management. Keep a backup of the server execution-log configuration before attaching, especially when administrators may edit it during a session.

### Path Transforms

`pathTransforms` maps between IDE paths and Lucee server paths. This is needed when your IDE sees files at different paths than Lucee does (e.g., Docker containers, remote servers).

For local debugging without containers, you may not need this - both your IDE and Lucee see files at the same path.

Example for Docker:

```json
"pathTransforms": [
  {
    "idePrefix": "/Users/dev/myproject",
    "serverPrefix": "/var/www"
  }
]
```

A breakpoint set on `/Users/dev/myproject/Application.cfc` maps to `/var/www/Application.cfc` on the server.

Multiple transforms can be specified - first match wins. Order them from most specific to least specific:

```json
"pathTransforms": [
  {
    "idePrefix": "/Users/dev/projects/subapp",
    "serverPrefix": "/var/www/subapp"
  },
  {
    "idePrefix": "/Users/dev/projects/app",
    "serverPrefix": "/var/www"
  }
]
```

## Examples

- [Docker](examples/docker/) - Lucee 7.1 running in Docker with the debugger extension, includes configs for VS Code, Neovim, and JetBrains

## Features

### writeDump / serializeJSON

Right-click on a variable in the debug pane to get `writeDump(x)` or `serializeJSON(x)` output in an editor tab.

![writeDump context menu](assets/dumpvar-context-menu.png)

### Watch Expressions

Support for conditional breakpoints, watch expressions, and REPL evaluation.

![watch features being used](assets/watch.png)

**Notes:**

- Conditional breakpoints evaluate to "false" if they fail (not convertible to boolean, or throw an exception)
- Footgun: `x = 42` (assignment) vs `x == 42` (equality check) - be careful!
- Watch/REPL evaluation that triggers additional breakpoints may cause deadlocks

### Debug Breakpoint Bindings

If breakpoints aren't binding, use the command palette and run "luceedebug: show class and breakpoint info" to inspect what's happening.

## Building from Source

### Build the Extension (.lex)

```bash
mvn clean install -Dgoal=install
```

Output: `target/debugger-extension-{version}.lex`

### Build the Agent Jar

```bash
cd agent && mvn clean package
```

Output: `agent/target/debugger-agent-{version}.jar`

### Build the VS Code Extension

```bash
cd vscode-client
npm install
npm run build-dev-windows  # Windows
npm run build-dev-linux    # Mac/Linux
```

## How It Works (Technical Details)

Both modes work by inserting debug hooks into Lucee's compiled bytecode, but they do it differently:

### Lucee Extension Mode

Lucee 7.1+ has native support for debuggers, building on the [execution log](https://docs.lucee.org/recipes/execution-log.html) infrastructure. Lucee's bytecode includes debug hook points that are statically disabled by default - when a debugger registers, these hooks are enabled and call back to the debugger at each debug point.

This is efficient because:

- Debug hooks are compiled directly into Lucee's bytecode
- Hooks are JIT-compiled away when no debugger is attached
- No bytecode rewriting or class retransformation needed
- Works on any JRE (no JDK/JDWP required)

### Java Agent Mode

For older Lucee versions, the debugger runs as a Java agent that instruments bytecode at runtime:

1. The agent connects to JDWP (Java Debug Wire Protocol) on the JVM
2. When Lucee loads a class, the agent intercepts and rewrites the bytecode to insert debug hooks
3. These hooks call back to the debugger agent when hit

This requires:

- A full JDK (not JRE) for JDWP support
- JVM startup flags to enable the agent and JDWP
- Bytecode instrumentation at class load time

**Note:** The bytecode instrumentation used with the agent can occasionally cause issues with complex CFCs, particularly those with many methods or deeply nested closures.

The Lucee extension/native approach avoids these issues since the debug hooks are part of Lucee's own bytecode generation.
