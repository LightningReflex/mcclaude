# Java package layout

The packages below are under `com.mcclaude.plugin`. Tests follow the packages they exercise.

| Package | Owns |
| --- | --- |
| (root) | Bukkit entry point, configuration, and the asynchronous editor JAR inventory used on startup and reload. |
| `rpc` | Relay connection, encrypted frames, request dispatch, and the shared structured tool error response. |
| `console` | Console capture and filters, remote command execution, and the in-game `/mcclaude` command. |
| `files` | Mounted file requests, path authorization, protected configuration, and Windows junction inspection. |
| `gui` | Inventory designer, item validation, revisions, and observers. |
| `metrics` | Metrics requests and sampling. |
| `server` | Server, plugin, player, and open inventory queries. |
| `skript` | Legacy Skript commands and the optional runtime, script files, and verified script operations. |
| `worldedit` | Capability detection, FAWE and standalone WorldEdit adapters, operation safety, plans, clipboards, schematics, and BlueMap views. |

`McClaudePlugin` owns lifecycle and shared configuration. RPC dispatch calls feature entry points. Console, file, GUI, legacy Skript, and server query handlers use the connection to reply. Skript uses console capture for legacy command output and the same `files` authorization policy as mounted requests. The capability reply combines Skript availability with the editor and renderer descriptors from `worldedit`.

Optional API access stays within the guarded discovery and runtime paths in `skript` and `worldedit`. The WorldEdit session reservation lives in the JVM platform MBean server, so it remains visible across plugin instances and classloaders.
