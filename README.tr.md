<div align="center">

# Flowyard

**Birbirine bağımlı görevlerden oluşan DAG'leri bir worker havuzunda çalıştıran, tek altyapısı PostgreSQL olan, hataya dayanıklı bir iş akışı motoru: çalışma ortasında bir worker'ı öldürün; motor kaçırılan heartbeat'i fark eder, görevi geri alır ve iş akışını tamamlar.**

[English](README.md) | Türkçe

[![CI](https://github.com/ayberkaarda/Flowyard/actions/workflows/ci.yml/badge.svg)](https://github.com/ayberkaarda/Flowyard/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

<img src="docs/images/design/01-run-detail.png" alt="Flowyard çalıştırma detay ekranının tasarım maketi: görevleri durumlarına göre renklendirilmiş iş akışı DAG'i, görev sayılarını gösteren çalıştırma başlığı ve canlı olay ve log paneli" width="900">

</div>

> **Yayın öncesi.** Motorun çekirdeği uçtan uca çalışıyor: döngü tespitli, sürümlenen iş akışı tanımları, çalıştırmalar, SKIP LOCKED ile görev alma döngüsü, fencing'li tamamlama ve alt görevlerin terfisi, heartbeat ile yenilenen lease'ler, lease reaper, full-jitter backoff ile yeniden denemeler ve yeniden kuyruğa alınabilen dead-letter kuyruğu. Hepsi REST API üzerinden kullanılabiliyor ve entegrasyon ile container testleriyle kapsanıyor. Canlı olay akışı ve dashboard şu anda geliştiriliyor (Faz 4); bu yüzden aşağıdaki görseller ekran görüntüsü değil, o dashboard'un tasarım maketleri. Ayrıntılar için [Proje durumu](#proje-durumu).

**Göz atmaya değer:**

- **Kuyruk PostgreSQL'in kendisi.** Redis yok, broker yok: bir worker hazır görevlerden `concurrency` kadarını tek bir `UPDATE ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED LIMIT n)` ifadesiyle alır. Böylece kuyruğa ekleme, durum değişiklikleri ve alt görev terfisi aynı transaction'ı paylaşır ve çift yazma (dual write) sorunu oluşmaz. Bir test 1.000 bağımsız görevi 8 worker'da çalıştırır ve her görevin tam olarak bir kez yürütüldüğünü doğrular ([ADR-0001](docs/adr/0001-postgres-skip-locked-queue.md), [Claim](docs/execution-model.md#claim)).
- **Her yazmada fencing token.** Her claim yeni bir `lease_token` üretir; heartbeat'ler, tamamlamalar, hatalar ve hatta görev log satırları `WHERE id = ? AND lease_token = ?` koşuluyla yazılır. Böylece lease'ini kaybetmiş bir worker ne güncel sahibin sonucunun üzerine yazabilir ne de bir sonraki denemenin loguna satır ekleyebilir ([ADR-0002](docs/adr/0002-lease-fencing-tokens.md), [Fencing](docs/execution-model.md#fencing)).
- **Lease kaybına worker kendi saatiyle karar verir.** Heartbeat'ler lease'i yeniler; `lease - heartbeat aralığı` boyunca hiçbir yenileme başarılı olmazsa worker, lease süresi dolmadan görevi bırakır. Böylece askıda kalan bir veritabanı bağlantısı, yerine başkası atanmışken çalışmaya devam eden bir "zombi" handler bırakamaz ([Heartbeats](docs/execution-model.md#heartbeats)).
- **Alt görev terfisi run satırı kilidi altında.** Her tamamlama önce run satırını kilitler; böylece aynı anda biten iki ebeveyn ortak alt görevlerini birlikte gözden kaçıramaz. Sınırlı bir güvenlik taraması (safety sweep), çöken bir worker'ın yarım bıraktığı her şey için aynı idempotent kuralları yeniden uygular ([Completion and promotion](docs/execution-model.md#completion-and-promotion), [Safety sweep](docs/execution-model.md#safety-sweep)).
- **Gerçek bir öldürme testi.** `KillWorkerContainerIT` iki worker sürecini container içinde çalıştırır, uzun bir görevi yürüten worker'a `SIGKILL` gönderir ve diğer worker'ın görevi lease + reaper aralığı içinde devraldığını ve çalıştırmanın başarıyla bittiğini doğrular. Testin kısa lease ayarıyla görev, öldürmeden yaklaşık 3,3 sn sonra geri alınıyor ([Tests](docs/execution-model.md#tests)).
- **Döngüyü adıyla söyleyen hatalar.** Tanımlar Kahn algoritmasıyla doğrulanır; sıralanamayan görevler içinde gerçek döngüler aranır. Böylece `400` yanıtı yalnızca "geçersiz" demek yerine `dependency cycle: a -> b -> c -> a` der ([Validation](docs/workflow-definition.md#validation)).

## Özellikler

- **İş akışı tanımları.** DAG'ler REST API üzerinden JSON olarak gönderilir; doğrulanır (bilinmeyen alanlar, limitler, tekrarlanan anahtarlar, bilinmeyen handler'lar, eksik bağımlılıklar, döngüler) ve bütün sorunlar tek seferde RFC 7807 `problem+json` olarak döner. Tanımlar sürümlenir: aynı tanım tekrar gönderilirse yeni bir şey oluşmaz, değişmiş bir tanım bir sonraki sürümü oluşturur.
- **Çalıştırmalar (run).** Bir çalıştırma, sabit bir tanım sürümünden tek transaction içinde oluşturulur; kök görevler `READY`, diğerleri `PENDING` olarak başlar ve ebeveynleri başarılı oldukça alt görevler terfi eder.
- **PostgreSQL üzerinde kalıcı kuyruk.** `SELECT ... FOR UPDATE SKIP LOCKED` ile görev alma, uyarlanabilir yoklama aralığı, görev başına bir virtual thread.
- **Lease ve heartbeat.** Varsayılan olarak 30 sn'lik lease'ler her 10 sn'de yenilenir; API içindeki lease reaper heartbeat göndermeyi bırakan worker'ların görevlerini geri alır, eski yazmalar fencing token'larla reddedilir.
- **Görev başına yeniden deneme politikası.** `maxAttempts`, full jitter'lı üstel backoff (`backoffMillis`, `maxBackoffMillis`) ve deneme başına `timeoutMillis`.
- **Dead-letter kuyruğu.** Deneme hakkı biten görevler nedenleri ve son hatalarıyla birlikte park edilir, alt görevleri `UPSTREAM_FAILED` olarak işaretlenir; `POST /dlq/{taskId}/requeue` onlara temiz bir başlangıç verir ve çalıştırmayı yeniden açar.
- **Idempotency anahtarları.** Çalıştırma başına bir kez işlenen, görev başına bir şablon (`{workflow}:{runId}:{taskKey}`) handler'lara iletilir; `http.call` bunu `Idempotency-Key` başlığı olarak gönderir.
- **Yerleşik handler'lar.** `echo`, `sleep`, `http.call` ve `fail.randomly` (seed verilebilir, kaos denemeleri için).
- **Düzgün kapanış.** Duran bir worker yeni görev almayı bırakır, süren görevlere bir bekleme süresi tanır, kalanları fencing'li bir güncellemeyle serbest bırakır.
- **Geliştiriliyor:** canlı olay akışı (PostgreSQL `LISTEN/NOTIFY`, Server-Sent Events ile dağıtılır) ve DAG grafiği, çalıştırma listesi, görev inceleyici ve dead-letter sayfasıyla React dashboard ([ADR-0003](docs/adr/0003-sse-over-websockets.md)).

Hedef dışı olanlar: rastgele kod yükleme veya sandbox (görev handler'ları worker kodunda kayıtlıdır) ve exactly-once teslim. Flowyard, idempotency anahtarlarıyla birlikte at-least-once teslim sağlar.

## Mimari

```mermaid
flowchart LR
  subgraph Clients
    UI["Web dashboard<br/>React + TS + React Flow"]
    CLI["REST client / CLI"]
  end
  subgraph Control["Control plane (Spring Boot)"]
    API["REST API<br/>workflows, runs, DLQ"]
    SCH["Scheduler<br/>promotes ready tasks"]
    REAP["Lease reaper<br/>reclaims expired leases"]
    SSE["Event stream<br/>SSE fan-out"]
  end
  subgraph Data["PostgreSQL"]
    T1[("workflow_def")]
    T2[("run / task_instance")]
    T3[("task_log")]
    T4[("dead_letter")]
  end
  subgraph Workers["Worker pool (N replicas)"]
    W1["Worker 1"]
    W2["Worker 2"]
    W3["Worker N"]
  end
  OTEL["OTel collector → Prometheus / Tempo / Grafana"]

  UI -- REST --> API
  CLI -- REST --> API
  UI -- SSE --> SSE
  API --> T1 & T2
  SCH --> T2
  REAP --> T2
  W1 & W2 & W3 -- "claim (SKIP LOCKED), heartbeat, complete" --> T2
  W1 & W2 & W3 -- logs --> T3
  T2 -- "LISTEN / NOTIFY" --> SSE
  SCH -- "attempts exhausted" --> T4
  Control -.-> OTEL
  Workers -.-> OTEL
```

Bu diyagramdaki olay akışı ve OpenTelemetry hattı hedef tasarımdır; Faz 4 ve Faz 5'te gelecekler.

**Kritik yol: claim, heartbeat, çökme, geri alma**

```mermaid
sequenceDiagram
  participant W1 as Worker 1
  participant DB as PostgreSQL
  participant R as Lease reaper
  participant W2 as Worker 2
  W1->>DB: UPDATE task SET state=RUNNING, lease_until=now()+30s ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED LIMIT 1)
  loop every 10s
    W1->>DB: heartbeat: lease_until = now()+30s WHERE id=? AND lease_token=?
  end
  Note over W1: process crashes
  R->>DB: find RUNNING tasks with lease_until < now()
  R->>DB: state=READY, attempt+1, available_at=now()+backoff(attempt)
  W2->>DB: claim (SKIP LOCKED) gets the task with a new lease_token
  W2->>DB: complete WHERE lease_token = new token (old token writes are rejected)
  DB-->>R: NOTIFY task_changed → SSE → dashboard turns node green
```

Yürütme durumunu değiştiren bütün SQL `common` modülündedir; yeniden deneme politikası, lease reaper ve dead-letter'dan yeniden kuyruğa alma da orada bir kez uygulanır. Böylece API ve worker'lar, bir hata nerede tespit edilirse edilsin ona aynı anlamı verir. Modelin tamamı [docs/execution-model.md](docs/execution-model.md) dosyasında, arkasındaki kararlar [docs/adr/](docs/adr/) klasöründe.

## Tasarım önizlemesi

Bunlar Faz 4'te geliştirilen dashboard'un tasarım maketleridir; dashboard yayınlandığında yerlerini gerçek ekran görüntüleri alacak.

### Çalıştırma detayı

Soldan sağa yerleştirilmiş iş akışı DAG'i, her görev durumuna göre renklendirilmiş; çalıştırma başlığı, görev sayıları ve canlı olay ve log paneli.

![Çalıştırma detayı maketi](docs/images/design/01-run-detail.png)

### Çalıştırma detayı, koyu tema

Aynı ekranın koyu teması.

![Çalıştırma detayı koyu tema maketi](docs/images/design/02-run-detail-dark.png)

### Çalıştırmalar

Son çalıştırmalar, en yeni en üstte; iş akışı ve sürümü, durum, görev ilerlemesi ve süre, iş akışına göre filtrelenebilir.

![Çalıştırma listesi maketi](docs/images/design/03-runs.png)

### Dead letter'lar

Dead-letter kuyruğundaki görevler; çalıştırmaları, iş akışı sürümü, hata nedeni, son hata ve deneme sayısıyla birlikte, her görev için bir yeniden kuyruğa alma eylemi.

![Dead letter maketi](docs/images/design/04-dead-letters.png)

### İş akışları

Kayıtlı iş akışları; en son sürüm, sürüm geçmişi ve saklanan tanım.

![İş akışları maketi](docs/images/design/05-workflows.png)

### Reddedilen döngü

`400` ile reddedilmiş bir tanım: adıyla gösterilen bağımlılık döngüsü dahil doğrulama ihlalleri.

![Reddedilen iş akışı döngüsü maketi](docs/images/design/06-workflow-cycle-rejected.png)

### Görev inceleyici

Tek bir görevin ayrıntıları: durum, denemeler, lease sahibi, idempotency anahtarı, girdi, çıktı, son hata ve deneme başına log satırları.

![Görev inceleyici maketi](docs/images/design/07-task-inspector.png)

### Kaos zaman çizelgesi

Çalıştırma ortasında öldürülen bir worker: kaçırılan heartbeat'ler, süresi dolan lease, görevi geri alan reaper ve görevi bitiren başka bir worker.

![Kaos zaman çizelgesi maketi](docs/images/design/08-chaos-timeline.png)

### Boş ve yükleniyor durumları

Her sayfanın henüz veri yokken ve veri yüklenirken gösterdikleri.

![Boş ve yükleniyor durumları maketi](docs/images/design/09-empty-loading-states.png)

### Tasarım sistemi

Her görev durumu için renk token'ları, tipografi (IBM Plex Sans ve Mono) ve ortak bileşenler.

![Tasarım sistemi maketi](docs/images/design/10-design-system.png)

## Teknoloji yığını

| Bileşen | Yol | Yığın |
|---|---|---|
| api | [`api`](api) | Java 21, Spring Boot 3.5 (virtual thread'ler), JDBC, Flyway migration'ları; REST API, güvenlik taraması, lease reaper |
| worker | [`worker`](worker) | Java 21, Spring Boot 3.5; claim döngüsü, heartbeat'ler, handler kaydı, yerleşik handler'lar |
| common | [`common`](common) | Yürütme SQL'i, yeniden deneme politikası, backoff, lease reaper, dead-letter'dan yeniden kuyruğa alma, iş akışı doğrulama |
| veritabanı | [`docker-compose.yml`](docker-compose.yml) | PostgreSQL 16, tek durum tutan bağımlılık |
| web | [`web`](web) | React 19, TypeScript 6, Vite 8, dagre yerleşimli React Flow (`@xyflow/react`), TanStack Query, React Router; Vitest ve ESLint |
| testler | | JUnit 5, Testcontainers (PostgreSQL ve gerçek worker container'ları) |
| derleme ve CI | [`build.gradle.kts`](build.gradle.kts), [`.github/workflows`](.github/workflows) | Gradle çok modüllü derleme, pnpm, Docker Compose, GitHub Actions |

## Hızlı başlangıç

**Gereksinimler:** Docker ve Docker Compose. Container dışında derlemek için: JDK 21; dashboard için Node.js 22.12 veya üstü ve pnpm.

```sh
git clone https://github.com/ayberkaarda/Flowyard.git
cd Flowyard
docker compose up --build
```

Bu komut PostgreSQL'i, http://localhost:8080 adresinde API'yi, bir worker'ı ve http://localhost:3000 adresinde dashboard'u başlatır. `scripts/smoke.sh` çalışan bir yığını kontrol eder (API sağlığı `UP`, dashboard `200`).

15 görevli örnek iş akışını kaydedin, bir çalıştırma başlatın ve izleyin:

```sh
# Register (201 for a new version, 200 if the definition is unchanged)
curl -s -X POST http://localhost:8080/workflows \
  -H 'Content-Type: application/json' --data @examples/etl-15.json

# Start a run of the latest version; the body is optional
curl -s -X POST http://localhost:8080/workflows/etl-nightly/runs \
  -H 'Content-Type: application/json' -d '{"params": {}}'

# Run state, task counts, tasks and edges (use the id returned above)
curl -s http://localhost:8080/runs/<run-id>

# Recent runs, and the dead-letter queue
curl -s 'http://localhost:8080/runs?page=0&size=20'
curl -s 'http://localhost:8080/dlq?page=0&size=20'

# Requeue a dead-lettered task
curl -s -X POST http://localhost:8080/dlq/<task-id>/requeue
```

Örnek `fail.randomly` kullandığı için bazı çalıştırmalar yeniden dener, birkaçı da bir görevi dead-letter kuyruğuna düşürebilir. Çökmeden kurtulmayı görmek için daha fazla worker çalıştırın (`docker compose up --scale worker=3`) ve bir çalıştırma sürerken bunlardan birini `docker kill` ile durdurun. Bütün endpoint'ler [docs/workflow-definition.md](docs/workflow-definition.md#endpoints) dosyasında listelenir.

## Testleri çalıştırma

```sh
./gradlew build                     # all modules, unit and integration tests, plus containerTest
./gradlew build -x containerTest    # skip the slower tests that start worker containers
./gradlew :api:containerTest        # only the container tests (the kill-worker test)

cd web
pnpm install
pnpm lint && pnpm test && pnpm build
```

Entegrasyon testleri PostgreSQL'i Testcontainers ile başlatır, bu yüzden Docker'ın çalışıyor olması gerekir. `container` etiketli testler gerçek worker boot jar'larını `eclipse-temurin:21-jre` container'larında çalıştırır; bunlar `check` ve `build` görevlerinin de içerdiği ayrı `containerTest` görevinde bulunur.

## CI

Tek bir workflow, `ci`, pull request'lerde ve `main` dalına yapılan push'larda salt okunur bir token ile çalışır:

- **backend:** JDK 21 ve `./gradlew build`, container testleri dahil.
- **web:** pnpm ve Node 22, `pnpm install --frozen-lockfile`, ardından lint, testler ve build.
- **smoke:** ikisinden sonra `docker compose up --wait` bütün yığını ayağa kaldırır ve `scripts/smoke.sh` kontrol eder.

Bir pull request ancak CI yeşilken birleştirilir.

## Güvenlik notları

Flowyard yayın öncesi aşamadadır ve yalnızca güvenilir bir ağda, örneğin kendi makinenizde çalıştırılmak üzere tasarlanmıştır:

- **Henüz kimlik doğrulama yok.** API'ye erişebilen herkes iş akışı kaydedebilir, çalıştırma başlatabilir ve dead-letter'daki görevleri yeniden kuyruğa alabilir.
- **`http.call` her hosta erişebilir.** URL'yi iş akışı tanımı belirler; worker, iç servisler dahil erişebildiği her adresi çağırır. Henüz bir izin listesi (allowlist) yok.
- **Varsayılan kimlik bilgileri.** Compose dosyası PostgreSQL için sabit geliştirme kimlik bilgileri kullanır ve portunu dışarı açar.
- **Mevcut önlemler:** istek gövdeleri ayrıştırılmadan önce boyutça sınırlanır, tanımlar sıkı doğrulanır (bilinmeyen alanlar reddedilir; görev, kenar ve girdi boyutu için limitler vardır), `http.call` yanıtları sınırlanır ve beklenmeyen hatalar iç ayrıntı vermeden genel bir `500` döner.

Bir güvenlik incelemesi sürüyor; bulguları, proje hazır ilan edilmeden önce düzeltilecek.

## Proje durumu

| Faz | Kapsam | Durum |
|---|---|---|
| P0 | İskelet: Gradle modülleri, Vite web uygulaması, PostgreSQL'li Compose, Flyway, CI | Tamamlandı |
| P1 | Tanımlar ve çalıştırmalar: döngüleri adıyla bildiren doğrulama, sürümlenen tanımlar, çalıştırma oluşturma | Tamamlandı |
| P2 | Görev alma ve yürütme: tek ifadelik SKIP LOCKED claim, handler kaydı, fencing'li tamamlama, run satırı kilidi altında alt görev terfisi, 1.000 görev x 8 worker exactly-once testi | Tamamlandı |
| P3 | Lease'ler, yeniden denemeler, DLQ: heartbeat ile lease yenileme ve süreye dayalı kayıp tespiti, lease reaper, full-jitter backoff, yeniden kuyruğa alınabilen dead-letter kuyruğu, worker öldürme container testi | Tamamlandı |
| P4 | Canlı olay akışı (`LISTEN/NOTIFY` ile SSE) ve dashboard: DAG grafiği, çalıştırmalar, görev inceleyici, dead-letter sayfası | Sürüyor |
| P5 | Gözlemlenebilirlik ve sağlamlaştırma: OpenTelemetry trace ve metrikleri, Grafana dashboard'u, benchmark | Planlandı |

P5'ten sonra isteğe bağlı modüller gelebilir; henüz takvime alınmadılar.

### Bilinen sınırlamalar

- **Kimlik doğrulama ve yetkilendirme yok**, `http.call` için de dışarı çıkış izin listesi yok (bkz. [Güvenlik notları](#güvenlik-notları)).
- **Exactly-once değil, at-least-once.** Lease'ini kaybeden bir worker, bunu fark etmeden önce yan etkilere yol açmış olabilir; handler'lar idempotent olmalıdır, idempotency anahtarları da bunun için vardır.
- **Reaper'ı ve güvenlik taramasını tek bir API örneği çalıştırır.** İki örnek olsaydı ikisi de çalıştırırdı; bu güvenlidir (her değişiklik fencing'lidir ve yeniden kontrol edilir) ama gereksizdir. Lider seçimi yok.
- **İş hacmi tek bir PostgreSQL örneğiyle sınırlı.** Görev alma, veritabanını uyarlanabilir bir aralıkla yoklar; henüz benchmark yapılmadı (Faz 5).
- **Henüz canlı güncelleme yok.** Faz 4 yayınlanana kadar çalıştırma durumu REST API üzerinden okunur ve dashboard yalnızca bir iskelettir.
- **Handler'lar worker'a derlenir.** Tasarım gereği kod yükleme yoktur.

## Proje yapısı

```text
Flowyard/
├── api/                   Kontrol düzlemi: REST API, güvenlik taraması, lease reaper, Flyway migration'ları
├── worker/                Worker: claim döngüsü, heartbeat'ler, görev çalıştırıcı, handler kaydı, yerleşik handler'lar
├── common/                Ortak yürütme SQL'i, yeniden deneme politikası, backoff, lease reaper, dead letter'lar, iş akışı doğrulama
├── web/                   React dashboard (Vite, React Flow)
├── examples/              Örnek iş akışı tanımları (etl-15.json)
├── scripts/               Çalışan yığın için smoke.sh
├── docs/                  Yürütme modeli, tanım formatı, ADR'ler, tasarım maketleri
├── .github/workflows/     CI: backend, web, compose smoke testi
├── docker-compose.yml     PostgreSQL, api, worker ve web
└── build.gradle.kts       Gradle çok modüllü derleme
```

## Dokümantasyon

Belgeler İngilizcedir.

| Belge | İçerik |
|---|---|
| [docs/workflow-definition.md](docs/workflow-definition.md) | Tanım formatı, yerleşik handler'lar, doğrulama ve hata kodları, limitler, sürümleme, endpoint'ler, çalıştırma oluşturma |
| [docs/execution-model.md](docs/execution-model.md) | Claim, heartbeat'ler, deneme zaman aşımı, fencing, tamamlama ve terfi, yeniden deneme politikası, lease reaper, dead-letter kuyruğu, güvenlik taraması, kapanış, ayarlar, testler |
| [docs/adr/](docs/adr/) | Mimari karar kayıtları: [0001](docs/adr/0001-postgres-skip-locked-queue.md) görev kuyruğu olarak PostgreSQL SKIP LOCKED, [0002](docs/adr/0002-lease-fencing-tokens.md) lease'ler, heartbeat'ler ve fencing token'lar, [0003](docs/adr/0003-sse-over-websockets.md) canlı dashboard için Server-Sent Events |

## Katkı

Bu kişisel bir portfolyo projesidir ve şu an dışarıdan katkıya açık değildir; issue'lar ve öneriler memnuniyetle karşılanır. Çalışma düzeni: her değişiklik için bir dal, küçük ve odaklı commit'ler, birleştirmeden önce yeşil CI.

## Lisans

[MIT Lisansı](LICENSE) ile yayımlanmıştır.
