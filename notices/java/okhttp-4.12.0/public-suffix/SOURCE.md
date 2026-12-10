# Public Suffix List source for OkHttp 4.12.0

The original OkHttp NOTICE accompanies
`com/mcclaude/libs/okhttp3/internal/publicsuffix/publicsuffixes.gz` in McClaude.jar.
The data is subject to MPL 2.0. The license text here comes from the
[Public Suffix List project](https://github.com/publicsuffix/list/blob/815dac29e09cf76936fe5e3a94ad835ac008b942/LICENSE).

Download the exact matching [snapshot in OkHttp's release source](https://raw.githubusercontent.com/square/okhttp/4984568367caaf359b82c452bd28b5e192824d1c/okhttp/src/test/resources/okhttp3/internal/publicsuffix/public_suffix_list.dat).
Use OkHttp's [4.12.0 generator](https://github.com/square/okhttp/blob/4984568367caaf359b82c452bd28b5e192824d1c/okhttp/src/test/java/okhttp3/internal/publicsuffix/PublicSuffixListGenerator.java)
with that snapshot. Its default network download follows the live list, so
use the frozen file to reproduce the bundled rules. For current list updates,
follow the [Public Suffix List project's access instructions](https://publicsuffix.org/list/).

| File or payload | SHA-256 |
| --- | --- |
| Frozen `public_suffix_list.dat` | `e8b273972eb5a70e888bd3e7d7c5b9b04e600a59d69def9136a74d70ae6fcdd3` |
| Bundled `publicsuffixes.gz` | `9af43e9995ec749e7a30eec4e5a87770d7e2027847084a07cca82060eff0c791` |
| Decompressed rule and exception tables | `5beda335cfa1a9a9f84c4d17f2267ad7304c3c23d14d41256032d78db274431f` |

Converting the frozen snapshot with the tagged generator's sorting, separate
exception table and big-endian size framing reproduces all 115,042 decompressed
bytes. This identifies the effective source rules. The original download metadata
and gzip encoder settings were not needed to establish that match. Before
publication, decide how to keep the corresponding data source available for the
intended distribution and whether to ship a copy alongside it.
