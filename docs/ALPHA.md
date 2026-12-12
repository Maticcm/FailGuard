# Local experimental cluster

Use isolated stock Paper 26.3 build 273 backends, stock Velocity 4.3.1 build 45, Java 25 and a dedicated MariaDB schema. Install the FailGuard Paper JAR on both backends and the FailGuard Velocity JAR on the proxy. The regular startup path remains inactive unless the plugin data directory contains the explicit experimental configuration.

## Provision configured startup

Set up TLS on MariaDB and create a dedicated schema and credentials before starting the servers. The bootstrap connection needs `CREATE`, `SELECT`, `INSERT` and `UPDATE` on that schema. Restrict its account to the intended hosts and require TLS. The installed plugins verify the server certificate and the configured hostname. Supply the intended CA certificate in `database.pem`. [MariaDB Connector/J TLS options](https://mariadb.com/docs/connectors/mariadb-connector-j/using-tls-ssl-with-mariadb-java-connector)

In `plugins/FailGuard` on Paper and `plugins/failguard` on Velocity, create `alpha.properties` and `database.password`. The latter contains that installation's database password on one line. Keep it private.

```properties
mode=experimental-single-chest
role=primary
stream=replace-with-one-shared-stream-uuid
player=replace-with-the-authorized-player-uuid
database.host=localhost
database.port=3306
database.schema=failguard_alpha
database.user=failguard_alpha
```

Give the second Paper installation `role=standby` and Velocity `role=proxy`. Keep the stream and player UUIDs identical on all three. Add `primary` and `standby` properties on Velocity with the distinct registered server names from `velocity.toml`. Replace or remove the stock example forced-hosts entries that target servers outside this installation.

Provision an Ed25519 key in the proxy data directory as `signing.p12` with alias `local` and keep its passphrase in `signing.password`. Keep the same key across process restarts.

```sh
keytool -genkeypair -alias local -keyalg Ed25519 -dname "CN=FailGuard local proxy" \
  -storetype PKCS12 -keystore signing.p12 -storepass:file signing.password
```

Start the stock servers normally. Both Paper installations should report `FAILGUARD_ALPHA_DATABASE_AUTHENTICATED` for their configured roles. Velocity should report `FAILGUARD_ALPHA_BOOT_AUTHENTICATED` after authenticating the database and persisting a signed boot. The installed plugins create the required tables and register the stream in the dedicated schema.

## Provision the initial replica receiver

For replication startup, use a fresh stream and add `replication.host` and `replication.port` to both Paper configurations. On primary these identify the standby endpoint. On standby they select its listener bind address. Place the Velocity signing certificate in `proxy-signing.pem` on both backends.

Give each Paper installation a TLS identity in `peer-tls.p12` and place its passphrase in `peer-tls.password`. Put only the opposite backend's endpoint certificate in `peer-tls.pem`. The replicated peer endpoint uses TLS 1.3 and mutual certificate authentication. Give standby a separate Ed25519 `signing.p12` with alias `local` and passphrase file `signing.password` for journal receipts.

Once Velocity signs boot 1, the configured primary can acquire the first SQL epoch and log `FAILGUARD_ALPHA_WRITER_ACQUIRED`. The standby adopts that epoch in its private journal and logs `FAILGUARD_ALPHA_REPLICA_RECEIVER_ACTIVE` when the listener is available. The prepare path checks the exact peer certificate and current owner on each request. These markers establish initial custody and listener availability. The gameplay and replacement-activation gates still apply independently.

## Configure the experimental gameplay candidate

Use disposable worlds, a fresh schema and private backend listeners. Enable Velocity modern forwarding with the matching secret in Paper. Copy the standby's exported Ed25519 signing certificate to `replica-signing.pem` on primary and Velocity.

On both Paper nodes select the same isolated single chest coordinates and pin the SHA-256 of the installed FailGuard Paper JAR.

```properties
chest.world=world
chest.x=2
chest.y=65
chest.z=2
deployment.sha256=replace-with-the-lowercase-paper-jar-sha256
```

In the primary world, prepare one single chest and one component-tagged stack of seven items. Put the stack in the chest for an initial withdrawal. Keep the configured player in survival mode near the chest, with empty visible inventory and cursor. The plugin opens the configured menu and offers one exact shift-left-click in the initial epoch. Other decoded gameplay inputs are refused. This profile assumes isolated stock servers and static test conditions.

Wait for `FAILGUARD_ALPHA_PROXY_ADMISSION` and `FAILGUARD_ALPHA_GAMEPLAY_ADMISSION epoch=1 writable=true` as well as receiver activation before connecting. A committed transfer that reaches its signed serving permit logs `FAILGUARD_ALPHA_GAMEPLAY_RELEASED`. After Velocity has withdrawn the old route and Paper has acquired replacement ownership, Paper stages and verifies the committed head. The first replacement logs `FAILGUARD_ALPHA_GAMEPLAY_ADMISSION epoch=2 writable=false`. A follow-up connection can only observe the recovered chest. The connected acceptance suite must still verify this candidate, reconstructed replica activation, protected writes after recovery and the second failover.
