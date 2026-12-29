# Third-Party Notices

The `storage-migrator` plugin JAR bundles the following third-party libraries.
The full license texts are shipped inside the JAR under `licenses/`.

| Component | Version | Maven coordinates | License | Project |
| --- | --- | --- | --- | --- |
| OSHI Core | 6.8.0 | `com.github.oshi:oshi-core` | MIT | <https://github.com/oshi/oshi> |
| Java Native Access (JNA) | 5.17.0 | `net.java.dev.jna:jna` | Apache-2.0 (dual-licensed with LGPL-2.1-or-later; this project uses it under Apache-2.0) | <https://github.com/java-native-access/jna> |
| JNA Platform | 5.17.0 | `net.java.dev.jna:jna-platform` | Apache-2.0 (dual-licensed with LGPL-2.1-or-later; this project uses it under Apache-2.0) | <https://github.com/java-native-access/jna> |

## Copyright notices

- OSHI Core: Copyright (c) 2010-2023 The OSHI Project Contributors (<https://github.com/oshi/oshi/graphs/contributors>)
- JNA and JNA Platform: Copyright (c) 2007 Timothy Wall and contributors

## License texts

- MIT (OSHI Core): [`licenses/OSHI-MIT.txt`](./licenses/OSHI-MIT.txt)
- Apache License 2.0 (JNA, JNA Platform): [`licenses/Apache-2.0.txt`](./licenses/Apache-2.0.txt)

JNA also ships its own `META-INF/LICENSE` file inside the bundled dependency
JAR, which is preserved in the plugin JAR.
