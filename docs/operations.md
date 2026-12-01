# ChronDB Operations Guide

This guide covers operational aspects of ChronDB, including installation, execution, monitoring, and maintenance.

## Installation

### Requirements

- Java 11+
- Git 2.25.0+
- 1GB+ RAM (recommended)
- Disk space proportional to data volume and history

### Installation via JAR

1. Download the latest JAR file from the releases page:

   ```sh
   curl -LO https://github.com/avelino/chrondb/releases/latest/download/chrondb.jar
   ```

2. Run the JAR:

   ```sh
   java -jar chrondb.jar
   ```

### Manual Compilation

1. Clone the repository:

   ```sh
   git clone https://github.com/avelino/chrondb.git
   cd chrondb
   ```

2. Compile the project:

   ```sh
   clojure -T:build uber
   ```

3. Run the generated JAR:

   ```sh
   java -jar target/chrondb.jar
   ```

## Running ChronDB

### Command Line Options

```sh
java -jar chrondb.jar [options]

Options:
  --config FILE         Path to configuration file
  --data-dir DIR        Directory for data storage
  --http-port PORT      Port for HTTP REST server
  --redis-port PORT     Port for Redis protocol server
  --pg-port PORT        Port for PostgreSQL protocol server
  --log-level LEVEL     Log level (debug, info, warn, error)
  --memory-limit MB     Memory limit in MB
```

### As a Systemd Service

1. Create a service file `/etc/systemd/system/chrondb.service`:

   ```toml
   [Unit]
   Description=ChronDB Chronological Database
   After=network.target

   [Service]
   User=chrondb
   Group=chrondb
   ExecStart=/usr/bin/java -jar /opt/chrondb/chrondb.jar --config /etc/chrondb/config.edn
   Restart=on-failure

   [Install]
   WantedBy=multi-user.target
   ```

2. Reload systemd:

   ```sh
   sudo systemctl daemon-reload
   ```

3. Start the service:

   ```sh
   sudo systemctl start chrondb
   ```

## Monitoring

ChronDB exposes metrics and health information for monitoring.

### Health Check Endpoint

```http
GET /api/v1/health
```

Response:

```json
{
  "status": "healthy",
  "version": "0.1.0",
  "uptime": "10h 30m",
  "memory": {
    "used": "256MB",
    "total": "1024MB"
  },
  "storage": {
    "size": "500MB",
    "documents": 1250
  }
}
```

### Logs

Logs contain detailed information about operations and errors. By default, they are sent to stdout or a file as configured.

### Prometheus Integration

ChronDB exposes metrics in Prometheus format at:

```http
GET /metrics
```

## Backup and Restoration

ChronDB usa Git internamente, então cada gravação gera commits imutáveis. A partir desta versão há suporte oficial a backup/restore completos e incrementais, tanto via CLI quanto via REST.

### Backup (CLI)

- Full tar.gz (default):

  ```bash
  clojure -M:run backup --output backups/full-2025-10-12.tar.gz
  ```

- Full bundle:

  ```bash
  clojure -M:run backup --output backups/full-main.bundle --format bundle
  ```

- Incremental bundle (desde commit base):

  ```bash
  clojure -M:run backup --format bundle --output backups/incr.bundle --base-commit <full-commit>
  ```

### Restore (CLI)

- Tar.gz:

  ```bash
  clojure -M:run restore --input backups/full-2025-10-12.tar.gz
  ```

- Bundle:

  ```bash
  clojure -M:run restore --input backups/full-main.bundle --format bundle
  ```

### Export/Import bundle (CLI)

```bash
clojure -M:run export-snapshot --output backups/main.bundle --refs refs/heads/main
clojure -M:run import-snapshot --input backups/main.bundle
```

### Scheduler (CLI)

```bash
clojure -M:run schedule --mode full --interval 60 --output-dir backups/
clojure -M:run cancel-schedule --id <job-id>
clojure -M:run list-schedules
```

### Backup via REST

- POST `/api/v1/backup` — body JSON `{"output":"/path/to/full.tar.gz","format":"tar.gz"}`
- POST `/api/v1/export` — JSON `{"output":"/path/to/main.bundle","refs":["refs/heads/main"]}`

### Restore via REST

- POST `/api/v1/restore` com upload multipart (campo `file`) e campo opcional `format`
- POST `/api/v1/import` com upload multipart (`file`) e flag `verify`

As respostas retornam status HTTP e o manifesto com checksum, refs inclusas e tipo (:full, :incremental).

> **Dica:** Incrementais suportam apenas formato bundle; para reconstruir completamente, aplique primeiro o full e depois os incrementais na ordem.

## Maintenance

### Compaction

ChronDB repacks a store on its own when it is opened, under
`chrondb.vacuum.mode`. To do it by hand, use Git directly against the data
directory:

```bash
git --git-dir=data gc --no-prune
```

`--no-prune` is what keeps this lossless, and it is exactly what ChronDB's own
pass does: repack, then drop the loose copies the new pack already holds. No
object is deleted.

> There is no `chrondb` subcommand for this. Earlier revisions of this page
> showed `java -jar chrondb.jar --command compact`; no `--command` option has
> ever existed.

This operation:

- Runs git gc to optimize the repository
- Rebuilds indices to improve search performance
- Optimizes the internal structure

### Vacuum

Every write leaves loose git objects behind. They cost disk and slow later
reads, because git opens them one file at a time instead of seeking into a
packfile. Vacuum repacks them.

Vacuum deletes nothing. Pruning is disarmed on each call, so unreachable
objects survive it and history stays intact. It reclaims the space that loose
objects waste, not the space that history occupies.

Two keys in the repository's git config control the automatic path. Both are
documented under [Repository maintenance](configuration.md#repository-maintenance):

- `chrondb.vacuum.mode` defaults to `off`, so no store ever repacks itself.
  Set it to `auto` to let a store vacuum when it opens and has crossed the
  threshold.
- `chrondb.vacuum.ceiling` defaults to `50000` loose objects. Above that the
  automatic path refuses and logs the command to run by hand, instead of
  blocking a store open for minutes.

The threshold is `gc.auto` divided by git's 256-way fanout, so the default
`gc.auto` of 6700 fires a vacuum once one sampled bucket holds 27 loose
objects. Sampling a single bucket rather than all 256 is what keeps the check
cheap enough to run on every open.

Expect it to be slow on a large store. One 8.1 GB store took 332 seconds to
repack, and came out at 38 MB. Every operation against that store waits for the
vacuum to finish, so run it when the wait is acceptable.

Ask before you act: `vacuum_stats()` reports `loose_sample`, `loose_estimate`,
`packs`, the `threshold` in force and whether the store `needs_vacuum`, without
changing anything.

### Background Reindexing

ChronDB mantém o índice Lucene sincronizado através de uma tarefa de reindexação em segundo plano. Sempre que `chrondb server` é iniciado, um processo assíncrono percorre commits existentes para garantir que documentos antigos também estejam presentes nos novos índices Lucene. A tarefa roda sem bloquear gravações ou leituras e respeita a ordem cronológica: novas confirmações continuam chegando enquanto a reindexação prossegue.

- **Inicialização resiliente**: após restaurações, importações ou grandes refatorações de esquema, o reindexador faz o catch-up automático para que a busca reflita imediatamente o estado do repositório Git.
- **Janela de manutenção recorrente**: além do bootstrap inicial, uma rotina programada executa a verificação/reindexação a cada hora (valor padrão). Esse intervalo é seguro para ambientes de produção porque processa batches incrementais e atualiza métricas de uso para o planejador de consultas.
- **Observabilidade**: logs no namespace `chrondb.index.lucene` indicam quando a reindexação começa e termina, bem como eventuais erros de documento. Métricas expostas em `chrondb.index.*` ajudam a acompanhar progresso e filas pendentes.
- **Uso recomendado**: após rodar `chrondb restore`, `import-snapshot` ou grandes cargas batch, aguarde a conclusão da tarefa em background ou monitore os logs antes de liberar novas buscas críticas.

### Updating

1. Stop the ChronDB service
2. Backup your data
3. Replace the JAR file with the new version
4. Start the service again

### Branch Management

Unused branches can be removed with Git, against the data directory:

```bash
git --git-dir=data branch -D test-branch
```

> There is no `chrondb` subcommand for this either. Deleting a branch discards
> every commit only it reached, so the documents on it are gone: this is one of
> the few lossy operations on a ChronDB store.

### Disk Space Monitoring

ChronDB will grow over time due to the historical storage nature. Monitor disk usage and configure retention policies if necessary.

## FFI / Language Bindings

Export and backup operations are available in all language bindings (Python, Rust,
Ruby, Node.js). Vacuum reached the Rust binding first and is not in the others
yet.

### Available Methods

| Operation | Python | Rust | Ruby | Node.js |
|-----------|--------|------|------|---------|
| Export to directory | `export_to_directory()` | `export_to_directory()` | `export_to_directory()` | `exportToDirectory()` |
| Create backup | `create_backup()` | `create_backup()` | `create_backup()` | `createBackup()` |
| Restore backup | `restore_backup()` | `restore_backup()` | `restore_backup()` | `restoreBackup()` |
| Export snapshot | `export_snapshot()` | `export_snapshot()` | `export_snapshot()` | `exportSnapshot()` |
| Import snapshot | `import_snapshot()` | `import_snapshot()` | `import_snapshot()` | `importSnapshot()` |
| Vacuum | — | `vacuum()` | — | — |
| Vacuum stats | — | `vacuum_stats()` | — | — |

See the individual [binding documentation](bindings/overview.md) for detailed usage examples.
