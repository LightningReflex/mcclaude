# McClaude shaded JAR notices

McClaude's own terms are in `mcclaude/LICENSE` in this directory.

| Bundled component | Upstream notice sources |
| --- | --- |
| OkHttp 4.12.0 | [Release license](https://github.com/square/okhttp/blob/4984568367caaf359b82c452bd28b5e192824d1c/LICENSE.txt). The embedded Public Suffix List has its original relocated NOTICE and [separate license and source information](okhttp-4.12.0/public-suffix/SOURCE.md). |
| Okio JVM 3.6.0 | [Release license](https://github.com/square/okio/blob/parent-3.6.0/LICENSE.txt). |
| Kotlin JVM stdlib, common metadata, JDK 7 and JDK 8 libraries 1.9.10 | [Release license and copyright](https://github.com/JetBrains/kotlin/tree/v1.9.10/license). The [upstream component inventory](https://github.com/JetBrains/kotlin/blob/v1.9.10/license/README.md) lists GWT-derived collections, Guava-derived unsigned utilities and Boost-derived JVM math functions. The accompanying third-party license files apply to these standard library portions. |
| JetBrains annotations 13.0 | [Published POM](https://repo.maven.apache.org/maven2/org/jetbrains/annotations/13.0/annotations-13.0.pom), [source attribution](https://repo.maven.apache.org/maven2/org/jetbrains/annotations/13.0/annotations-13.0-sources.jar) and [Apache-2.0 text](https://www.apache.org/licenses/LICENSE-2.0.txt). |
| JNA 5.15.0, including native dispatch libraries | [Release license statement](https://github.com/java-native-access/jna/blob/5.15.0/LICENSE) offers Apache-2.0 or LGPL-2.1-or-later. Both upstream texts accompany the statement. The [bundled native libffi notice](https://github.com/java-native-access/jna/blob/5.15.0/native/libffi/LICENSE) is included separately. Select and document applicable distribution terms before publishing. |
| Unicode simple case-fold data | The earlier `META-INF/LICENSE-Unicode-Data.txt` remains alongside the packaged resources. [Unicode License V3](https://www.unicode.org/license.txt). |

These notices document the packaged dependencies. Distribution of the plugin
with its direct editor API integrations remains a separate decision.
