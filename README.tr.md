<div align="center">

# Flowyard

**Birbirine bağımlı görevlerden oluşan DAG'leri bir worker havuzunda çalıştıran, tek altyapısı PostgreSQL olan, hataya dayanıklı bir iş akışı motoru: çalışma ortasında bir worker'ı öldürün; motor kaçırılan heartbeat'i fark eder, görevi geri alır ve iş akışını tamamlar.**

[English](README.md) | Türkçe

[![CI](https://github.com/ayberkaarda/Flowyard/actions/workflows/ci.yml/badge.svg)](https://github.com/ayberkaarda/Flowyard/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

<img src="docs/images/app/01-run-live.png" alt="15 görevli etl-nightly iş akışının canlı bir çalıştırmasını gösteren Flowyard dashboard'u: soldan sağa yerleştirilmiş DAG'de 8 görev başarılı, join-orders-customers çalışıyor, kalanlar bekliyor; kalan lease süresini ve idempotency anahtarını gösteren görev paneli ve süren denemeyi takip eden canlı log" width="900">

</div>

> **Yayın öncesi.** Faz 0-5 tamamlandı: döngü tespitli, sürümlenen iş akışı tanımları, çalıştırmalar, SKIP LOCKED ile görev alma döngüsü, fencing'li tamamlama ve alt görevlerin terfisi, heartbeat ile yenilenen lease'ler, lease reaper, full-jitter backoff ile yeniden denemeler, yeniden kuyruğa alınabilen dead-letter kuyruğu, canlı olay akışı ve React dashboard; operatör token'ı ile kimlik doğrulama ve çalıştırma iptali; Faz 5'te de Prometheus metrikleri, OpenTelemetry trace'leri, bir Grafana dashboard'u, bir benchmark ve run kilidi olmadan görev tamamlama. Hepsi entegrasyon, container ve tarayıcı üzerinden uçtan uca testlerle kapsanıyor. Sırada `NOTIFY` kaynaklı iş hacmi tavanını kaldıracak bir olay outbox'ı (ADR-0005, tasarım aşamasında), ardından isteğe bağlı modüller var. Ayrıntılar için [Proje durumu](#proje-durumu).

**Göz atmaya değer:**

- **Kuyruk PostgreSQL'in kendisi.** Redis yok, broker yok: bir worker hazır görevlerden `concurrency` kadarını tek bir `UPDATE ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED LIMIT n)` ifadesiyle alır. Böylece kuyruğa ekleme, durum değişiklikleri ve alt görev terfisi aynı transaction'ı paylaşır ve çift yazma (dual write) sorunu oluşmaz. Bir test 1.000 bağımsız görevi 8 worker'da çalıştırır ve her görevin tam olarak bir kez yürütüldüğünü doğrular ([ADR-0001](docs/adr/0001-postgres-skip-locked-queue.md), [Claim](docs/execution-model.md#claim)).
- **Her yazmada fencing token.** Her claim yeni bir `lease_token` üretir; heartbeat'ler, tamamlamalar, hatalar ve hatta görev log satırları `WHERE id = ? AND lease_token = ?` koşuluyla yazılır. Böylece lease'ini kaybetmiş bir worker ne güncel sahibin sonucunun üzerine yazabilir ne de bir sonraki denemenin loguna satır ekleyebilir ([ADR-0002](docs/adr/0002-lease-fencing-tokens.md), [Fencing](docs/execution-model.md#fencing)).
- **Lease kaybına worker kendi saatiyle karar verir.** Heartbeat'ler lease'i yeniler; `lease - heartbeat aralığı` boyunca hiçbir yenileme başarılı olmazsa worker, lease süresi dolmadan görevi bırakır. Böylece askıda kalan bir veritabanı bağlantısı, yerine başkası atanmışken çalışmaya devam eden bir "zombi" handler bırakamaz ([Heartbeats](docs/execution-model.md#heartbeats)).
- **Run kilidi olmadan tamamlama.** Başarılı bir tamamlama yalnızca kendi satırını ve doğrudan alt görevlerini, tek bir ifadede artan `id` sırasıyla kilitler; ardından alt görevleri, snapshot'ı bu kilitlerden sonra alınan ayrı bir ifadeyle terfi ettirir. Böylece aynı anda biten iki ebeveyn ortak alt görevlerini birlikte gözden kaçıramaz. Çalıştırmanın bitip bitmediği commit'ten sonra kontrol edilir, bu yüzden aynı anda biten görevlerin sonuncusu her başarıyı görür. Yarış durumları deterministik ve stres testleriyle kapsanıyor (kardeş ebeveynler, iki "son" tamamlayıcı, tamamlamaya karşı iptal, deadlock'a karşı denetlenen rastgele bir karışım); sınırlı bir güvenlik taraması (safety sweep) da çöken bir worker'ın yarım bıraktığı her şey için aynı idempotent kuralları yeniden uygular ([ADR-0004](docs/adr/0004-completion-without-run-lock.md), [Completion and promotion](docs/execution-model.md#completion-and-promotion), [Safety sweep](docs/execution-model.md#safety-sweep)).
- **İstekten her göreve tek bir trace.** API, çalıştırmayı oluşturan span'in W3C `traceparent` değerini her görevle birlikte saklar; her worker da denemenin span'ini bunun alt span'i olarak başlatır. Böylece tek bir trace, `POST /workflows/{name}/runs` isteğinden her görev denemesine kadar, hangi worker'da çalışırsa çalışsın ve yeniden denemeler boyunca uzanır. Metrikler (kuyruk derinliği, claim gecikmesi, görev süresi, yeniden denemeler, heartbeat'ler, dolu slotlar) host'a hiç açılmayan ayrı bir yönetim portundan sunulur ([Gözlemlenebilirlik](#gözlemlenebilirlik), [docs/observability.md](docs/observability.md)).
- **Gerçek bir öldürme testi.** `KillWorkerContainerIT` iki worker sürecini container içinde çalıştırır, uzun bir görevi yürüten worker'a `SIGKILL` gönderir ve diğer worker'ın görevi lease + reaper aralığı içinde devraldığını ve çalıştırmanın başarıyla bittiğini doğrular. Testin kısa lease ayarıyla görev, öldürmeden yaklaşık 3,3 sn sonra geri alınıyor ([Tests](docs/execution-model.md#tests)).
- **Döngüyü adıyla söyleyen hatalar.** Tanımlar Kahn algoritmasıyla doğrulanır; sıralanamayan görevler içinde gerçek döngüler aranır. Böylece `400` yanıtı yalnızca "geçersiz" demek yerine `dependency cycle: a -> b -> c -> a` der ([Validation](docs/workflow-definition.md#validation)).
- **Canlı güncellemeler doğrudan veritabanından.** Trigger'lar her durum değişikliğini, lease yenilemesini ve log satırını aynı transaction içinde bir olay outbox tablosuna yazar; API commit edilmiş satırları 20 ms'de bir okur, böylece akış geri alınmış (rollback) bir değişikliği asla göstermez ve birbirine bağlı değişiklikler commit sırasıyla gelir. API bunları Server-Sent Events ile dağıtır; tarayıcı akışı 30 sn içinde geçerliliğini yitiren tek kullanımlık bir bilet (ticket) ile açar, böylece operatör token'ı hiçbir URL'de görünmez. Tarayıcı üzerinden çalışan uçtan uca test, veritabanı zaman damgasından sayfaya varışa kadar geçen teslim süresini ölçer ve 95. yüzdeliğin 300 ms'nin altında olduğunu doğrular; son CI çalıştırmalarında medyan 4-6 ms, 95. yüzdelik 13-35 ms ölçüldü ([Event stream](docs/api.md#event-stream-get-events), [ADR-0003](docs/adr/0003-sse-over-websockets.md)).
- **Varsayılan olarak kilitli.** Her route operatör token'ı ister ve API token olmadan başlamayı reddeder. `http.call` loopback, özel ağ, link-local ve diğer iç hedefleri izin verilmedikçe reddeder ve kontrolü host adının gerçekten çözümlendiği, bağlantının açıldığı adres üzerinde yapar; böylece DNS rebinding ile atlatılamaz. Her yönlendirme (redirect) adımı yeniden kontrol edilir. API ve worker PostgreSQL'e yalnızca satır okuyup yazabilen, superuser olmayan bir rolle bağlanır ([Authentication](docs/api.md#authentication), [http.call destinations](docs/workflow-definition.md#httpcall-destinations-and-redirects), [Database roles](docs/deployment.md#database-roles)).

## Demo

<img src="docs/images/app/demo.webp" alt="Flowyard dashboard'unun kaydı: bir çalıştırma başlar, görev düğümleri başarılı oldukça yeşile döner, bir worker görevin ortasında öldürülür, lease süresi dolunca görevi başka bir worker geri alır ve çalıştırma tamamlanır" width="900">

Kayıt, çalışan bir yığına bağlı gerçek dashboard'u gösterir: bir worker görev çalıştırırken öldürülür, lease reaper görevi başka bir worker'a verir ve çalıştırma yine de tamamlanır.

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
- **Çalıştırma iptali.** `POST /runs/{id}/cancel` çalıştırmayı ve bitmemiş bütün görevlerini tek transaction içinde iptal eder; süren bir deneme fencing ile dışarıda bırakılır ve sonucu atılır ([Cancel](docs/execution-model.md#cancel)).
- **Canlı olay akışı.** Trigger'ların aynı transaction içinde yazdığı ve API'nin snapshot imleciyle okuduğu bir olay outbox tablosu, Server-Sent Events ile dağıtılır; istemci başına sınırlı kuyruklar, keepalive'lar ve okuyucu yeniden bağlandığında bir resync sinyali ([docs/api.md](docs/api.md#event-stream-get-events)).
- **Dashboard.** Canlı DAG grafiği, çalıştırma listesi, deneme geçmişi ve canlı log içeren görev inceleyici, iş akışı sürümleri, reddedilen döngüleri gösteren tanım editörü, dead-letter sayfası, iptal ve yeniden kuyruğa alma eylemleri ve koyu temayla React uygulaması.
- **Operatör token'ı.** Tek bir bearer token, API'nin bütün route'larını ve dashboard girişini korur; sağlık kontrolleri açık kalır ([Authentication](docs/api.md#authentication)).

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
  T2 -- "event outbox" --> SSE
  SCH -- "attempts exhausted" --> T4
  Control -.-> OTEL
  Workers -.-> OTEL
```

Bu diyagramdaki her şey çalışıyor. Gözlemlenebilirlik container'ları yalnızca `observability` compose profiliyle başlar: trace'ler OTel collector üzerinden Tempo'ya gider, Prometheus da metrikleri doğrudan yönetim portlarından toplar ([Gözlemlenebilirlik](#gözlemlenebilirlik)).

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
  DB-->>R: outbox row task.state_changed → SSE → dashboard turns node green
```

Yürütme durumunu değiştiren bütün SQL `common` modülündedir; yeniden deneme politikası, lease reaper ve dead-letter'dan yeniden kuyruğa alma da orada bir kez uygulanır. Böylece API ve worker'lar, bir hata nerede tespit edilirse edilsin ona aynı anlamı verir. Modelin tamamı [docs/execution-model.md](docs/execution-model.md) dosyasında, arkasındaki kararlar [docs/adr/](docs/adr/) klasöründe.

## Ekran görüntüleri

Çalışan yığından (`docker compose up`) headless bir tarayıcıyla alınmıştır.

### Canlı çalıştırma

Süren bir çalıştırma: DAG olay akışından gelen değişikliklerle dolar, seçili görev kalan lease süresini ve idempotency anahtarını gösterir, canlı log da süren denemeyi takip eder.

![etl-nightly iş akışının canlı çalıştırması](docs/images/app/01-run-live.png)

### Canlı çalıştırma, koyu tema

Aynı ekranın koyu teması.

![Koyu temada canlı çalıştırma](docs/images/app/02-run-live-dark.png)

### Çalıştırmalar

Son çalıştırmalar, en yeni en üstte; durum, görev başına ilerleme noktaları, başlama zamanı ve süre. Duruma ve iş akışına göre filtrelenebilir, canlı güncellenir.

![Çalıştırma listesi](docs/images/app/03-runs.png)

### Dead letter'lar

Deneme hakkı biten görevler; burada hedef politikasının reddettiği, özel bir adrese giden bir `http.call`. Son hata, deneme geçmişi, bekleyen alt görevler ve yeniden kuyruğa alma eylemiyle.

![Dead-letter kuyruğu](docs/images/app/04-dead-letters.png)

### İş akışları

Kayıtlı iş akışları, sürüm geçmişleri ve seçili sürümün saklanan tanımı.

![İş akışları ve sürümleri](docs/images/app/05-workflows.png)

### Reddedilen döngü

Döngü içeren bir tanımı kaydetmeye çalışmak: `400` problem yanıtı döngüyü adıyla söyler, editör döngüyü oluşturan satırları işaretler ve döngü çizilir.

![Bağımlılık döngüsü yüzünden reddedilen iş akışı kaydı](docs/images/app/06-register-cycle.png)

### İptal edilen çalıştırma

Bir görev çalışırken iptal edilen çalıştırma: bitmemiş görevler `Cancelled` olur ve log, süren denemenin fencing ile dışarıda bırakıldığını kaydeder.

![İptal edilen çalıştırma](docs/images/app/07-run-cancelled.png)

### Giriş

Dashboard operatör token'ını ister ve yalnızca açık tarayıcı sekmesinde tutar.

![Giriş ekranı](docs/images/app/08-sign-in.png)

### Öldürülen worker, geri alınan görev

`reconcile` görevini çalıştıran worker öldürüldü: lease süresi dolunca 1. deneme geri alındı olarak işaretlenir, 2. deneme diğer worker'da çalışır.

![Öldürülen bir worker'dan geri alınan görevli çalıştırma](docs/images/app/09-run-retry.png)

### Tasarım sistemi

Tasarım aşamasından: her görev durumu için renk token'ları, tipografi (IBM Plex Sans ve Mono) ve ortak bileşenler.

![Tasarım sistemi](docs/images/design/10-design-system.png)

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

API'nin her route'u, `FLOWYARD_API_TOKEN` değişkeninden okunan operatör token'ını ister. Compose, belgelenmiş bir geliştirme varsayılanına geri düşer; API bunu kabul eder ama yüksek sesle uyarı loglar. Yığına sizden başka biri erişebilmeden önce kendi token'ınızı belirleyin (varsayılan değer ve diğer gizli bilgiler [docs/deployment.md](docs/deployment.md#secrets-to-change) dosyasında listelenir):

```sh
git clone https://github.com/ayberkaarda/Flowyard.git
cd Flowyard
export FLOWYARD_API_TOKEN="$(openssl rand -base64 32)"   # at least 24 characters
docker compose up --build
```

Bu komut PostgreSQL'i, http://localhost:8080 adresinde API'yi, bir worker'ı ve http://localhost:3000 adresinde dashboard'u başlatır; dashboard'a aynı token ile giriş yaparsınız. İki port da `127.0.0.1` adresine bağlıdır. `scripts/smoke.sh` çalışan bir yığını kontrol eder (API sağlığı `UP`, token olmadan `401`, token ile `200`, dashboard `200`).

15 görevli örnek iş akışını kaydedin, bir çalıştırma başlatın ve izleyin:

```sh
AUTH="Authorization: Bearer $FLOWYARD_API_TOKEN"

# Register (201 for a new version, 200 if the definition is unchanged)
curl -s -X POST http://localhost:8080/workflows -H "$AUTH" \
  -H 'Content-Type: application/json' --data @examples/etl-15.json

# Start a run of the latest version; the body is optional
curl -s -X POST http://localhost:8080/workflows/etl-nightly/runs -H "$AUTH" \
  -H 'Content-Type: application/json' -d '{"params": {}}'

# Run state, task counts, tasks and edges (use the id returned above)
curl -s -H "$AUTH" http://localhost:8080/runs/<run-id>

# Recent runs, and the dead-letter queue
curl -s -H "$AUTH" 'http://localhost:8080/runs?page=0&size=20'
curl -s -H "$AUTH" 'http://localhost:8080/dlq?page=0&size=20'

# Requeue a dead-lettered task
curl -s -X POST -H "$AUTH" http://localhost:8080/dlq/<task-id>/requeue

# Cancel a run that has not finished (409 if it already has)
curl -s -X POST -H "$AUTH" http://localhost:8080/runs/<run-id>/cancel
```

Bir çalıştırmanın olay akışını izleyin. Başlık gönderebilen bir istemci token'ı doğrudan kullanabilir; tarayıcı ise 30 sn geçerli, tek kullanımlık bir bilet kullanır:

```sh
# With the token
curl -N -H "$AUTH" "http://localhost:8080/events?runId=<run-id>"

# With a ticket, as the dashboard does
TICKET=$(curl -s -X POST -H "$AUTH" http://localhost:8080/events/tickets | sed 's/.*"ticket":"\([^"]*\)".*/\1/')
curl -N "http://localhost:8080/events?ticket=$TICKET&runId=<run-id>"
```

Örnek `fail.randomly` kullandığı için bazı çalıştırmalar yeniden dener, birkaçı da bir görevi dead-letter kuyruğuna düşürebilir. Çökmeden kurtulmayı görmek için daha fazla worker çalıştırın (`docker compose up --scale worker=3`) ve bir çalıştırma sürerken bunlardan birini `docker kill` ile durdurun. Bütün endpoint'ler ve olaylar [docs/api.md](docs/api.md) dosyasında listelenir.

## Gözlemlenebilirlik

`observability` compose profili bir OpenTelemetry collector, Tempo, Prometheus ve hazır bir dashboard'la gelen Grafana ekler:

```sh
docker compose --profile observability up -d
docker compose --profile observability up -d --scale worker=3   # several workers
```

Grafana http://localhost:3001 adresinde (anonim izleyici olarak açılır, ana sayfa *Flowyard* dashboard'udur; yönetici girişi `admin` / `GRAFANA_ADMIN_PASSWORD`), Prometheus ise http://localhost:9090 adresindedir; ikisi de `127.0.0.1` adresine bağlıdır. Profil olmadan bu container'ların hiçbiri oluşmaz ve tracing kapalıdır; metrikler ise her zaman sunulur.

- **Metrikler.** API ve her worker `/actuator/prometheus` yolunu ayrı bir yönetim portundan sunar (API `9464`, worker `9465`). Bu portta kimlik doğrulama olmadığı için host'a hiç açılmaz; ona yalnızca compose ağındaki Prometheus erişir. Temel metrikler: kuyruk derinliği (`flowyard_tasks{state}`, `flowyard_runs{state}`, `flowyard_dead_letters`), claim gecikmesi (`flowyard_claim_duration_seconds`), kuyrukta bekleme (`flowyard_task_queue_wait_seconds`), handler'a ve sonuca göre görev süresi (`flowyard_task_duration_seconds`), iş hacmi (`flowyard_claimed_tasks_total`), yeniden denemeler ve geri almalar (`flowyard_retries_scheduled_total{kind}`, `flowyard_reaper_reclaimed_total`), heartbeat'ler (`flowyard_heartbeats_total{result}`) ve dolu slotlar (`flowyard_worker_slots_busy`).
- **Trace'ler.** Çalıştırma oluşturan her istek için bir trace: HTTP span'i, `run create` transaction'ı ve onun altında, worker'larda deneme başına bir `task <key>` span'i; claim ve tamamlama ifadeleri de bunların alt span'leri. Grafana'da Explore altında, *Tempo* veri kaynağıyla aranabilir.

<img src="docs/images/app/grafana.png" alt="Yük altındaki Flowyard Grafana dashboard'u: çalışan görevler, hazır görev birikimi, dead letter'lar, saniyede yeniden deneme, claim gecikmesi p99 ve aktif worker'lar için özet paneller; duruma göre kuyruk derinliği ve iş hacmi grafikleri; handler'a göre görev süresi, claim gecikmesi ve kuyrukta bekleme; heartbeat'ler, yeniden denemeler ve geri almalar, worker başına dolu slotlar; canlı olay hızı, duruma göre görevler ve çalıştırmalar ve son trace'lerin tablosu" width="900">

Bütün metrikler, örnek PromQL sorguları, trace yapısı ve tracing ayarları [docs/observability.md](docs/observability.md) dosyasında.

## Benchmark'lar

`scripts/bench.sh` PostgreSQL'i, API'yi ve worker'ları ayrı bir compose projesi olarak başlatır ve veritabanı zaman damgalarından ölçer: tek bir çalıştırmada ve 16 eşzamanlı çalıştırmaya bölünmüş 2.000 bağımsız `echo` görevi, claim gecikmesi için 30 görevlik bir zincir ve öldürülen bir worker'dan sonra kurtarma. Tek bir masaüstü makinede (Windows üzerinde Docker Desktop, worker başına 8 slot, tek bir PostgreSQL 16 container'ı), [ADR-0004](docs/adr/0004-completion-without-run-lock.md) sonrasında:

| Worker | Slot | Görev/sn | Görev/sn, 16 çalıştırma | Claim gecikmesi p50 / p99 (ms) |
|---:|---:|---:|---:|---:|
| 1 | 8 | 290 | 284 | 199 / 199 |
| 2 | 16 | 294 | 280 | 189 / 199 |
| 4 | 32 | 291 | 280 | 10 / 187 |
| 8 | 64 | 297 | 290 | 6 / 162 |
| 16 | 128 | 294 | 296 | 7 / 124 |

30 sn lease, 10 sn heartbeat ve 5 sn reaper aralığıyla, 15 sn'lik bir `sleep` görevi sırasında bir worker öldürüldüğünde: lease öldürmeden 26,6 sn sonra doluyor, görevi diğer worker 29,0 sn sonra geri alıyor, çalıştırma 44,0 sn sonra 2 denemede `SUCCEEDED` oluyor.

İş hacmi worker sayısıyla artmıyor; bu worker'ların değil veritabanının bir özelliği. `echo` hiçbir iş yapmadığı için ölçülen şey görev başına koordinasyon maliyeti. Her claim, tamamlama ve log satırı olay trigger'ları üzerinden `NOTIFY` gönderir; PostgreSQL ise bildirim kuyruğu kilidini commit'in hemen öncesinden WAL flush'ı bitene kadar aynı anda yalnızca tek bir transaction'a verir ve meşgul bağlantıların %96'sı bu kilidi bekler. ADR-0004 önceki run satırı darboğazını kaldırdı (16 eşzamanlı çalıştırma artık tek çalıştırma kadar hızlı), ama tavan bildirim gönderen commit'lere kaydı. Sıradaki adım, worker transaction'ları içindeki `pg_notify` yerine API'nin izlediği bir olay outbox'ı (ADR-0005, tasarım aşamasında). Gerçek iş yapan görevler slot başına saniyede daha az tamamlanır ve bu tavanın altında kalır.

```sh
bash scripts/bench.sh                                   # full run: 1, 2, 4, 8 and 16 workers, plus recovery
bash scripts/bench.sh --workers "1 2" --tasks 200 --no-recovery   # quick check
```

Makine, bütün ayarlar, yöntem, öncesi ve sonrası rakamları ve çekinceler [docs/benchmarks.md](docs/benchmarks.md) dosyasında.

## Testleri çalıştırma

```sh
./gradlew build                     # all modules, unit and integration tests, plus containerTest
./gradlew build -x containerTest    # skip the slower tests that start worker containers
./gradlew :api:containerTest        # only the container tests (the kill-worker test)

cd web
pnpm install
pnpm lint && pnpm test && pnpm build
pnpm exec playwright install chromium   # once
pnpm e2e                                # browser end-to-end tests against a running stack
```

Entegrasyon testleri PostgreSQL'i Testcontainers ile başlatır, bu yüzden Docker'ın çalışıyor olması gerekir. `container` etiketli testler gerçek worker boot jar'larını `eclipse-temurin:21-jre` container'larında çalıştırır; bunlar `check` ve `build` görevlerinin de içerdiği ayrı `containerTest` görevinde bulunur. Uçtan uca testler headless Chromium ile http://localhost:3000 adresine (`E2E_BASE_URL`) bağlanır ve `FLOWYARD_API_TOKEN` ile giriş yapar.

## CI

Tek bir workflow, `ci`, pull request'lerde ve `main` dalına yapılan push'larda salt okunur bir token ile çalışır:

- **backend:** JDK 21 ve `./gradlew build`, container testleri dahil.
- **web:** pnpm ve Node 22, `pnpm install --frozen-lockfile`, ardından lint, testler ve build.
- **smoke:** ikisinden sonra `docker compose up --wait` bütün yığını ayağa kaldırır ve `scripts/smoke.sh` kontrol eder.
- **e2e:** smoke'tan sonra yığın yeniden başlatılır ve Playwright testleri ona karşı headless Chromium ile çalışır: canlı güncellemeler ve gecikme ölçümüyle başarıyla biten bir çalıştırma, reddedilen bir döngü ve iptal edilen bir çalıştırma.
- **bench-smoke:** `main` dalına yapılan push'larda küçük bir `scripts/bench.sh` çalıştırması (1 ve 2 worker, 200 görev) benchmark'ın hâlâ çalıştığını gösterir; runner üzerindeki rakamlar karşılaştırılabilir değildir.

Bir pull request ancak CI yeşilken birleştirilir.

## Güvenlik notları

Flowyard yayın öncesi aşamadadır. Kendi makinenizde güvenle çalıştırılabilir ve daha fazlası için sağlamlaştırılmıştır, ancak tek bir operatörü vardır ve kullanıcı hesabı yoktur:

- **Token ile kimlik doğrulama, kapalı varsayılan (fail closed).** Sağlık kontrolleri dışında her route `Authorization: Bearer <token>` ister; token sabit zamanda karşılaştırılır. API token olmadan ya da 24 karakterden kısa bir token ile başlamayı reddeder ve compose varsayılanı kullanıldığı sürece yüksek sesle uyarı loglar. Olay akışı bunun yerine tek kullanımlık bir bilet kabul eder, böylece token hiçbir zaman URL içinde taşınmaz ([Authentication](docs/api.md#authentication)).
- **Dar ağ yüzeyi.** Compose, API'yi ve dashboard'u `127.0.0.1` adresine bağlar; PostgreSQL ve kimlik doğrulamasız metrik portları hiç dışarı açılmaz; observability profili de Grafana'yı ve Prometheus'u `127.0.0.1` adresine bağlar. Başka makinelere sunmak için önüne TLS'li bir reverse proxy koyun ([Network exposure](docs/deployment.md#network-exposure)).
- **En az yetkili veritabanı rolleri.** Migration'lar şema sahibi rolle, API ve worker ise yalnızca satır okuyup yazabilen bir rolle çalışır; ikisi de superuser değildir ([Database roles](docs/deployment.md#database-roles)).
- **`http.call` hedef politikası.** Loopback, özel ağ, link-local (bulut metadata adresi dahil), CGNAT ve diğer genel olmayan adresler ile bunları içeren IPv6 biçimleri reddedilir. Kontrol, bağlantının açıldığı adresler üzerinde yapılır; her yönlendirme adımı yeniden kontrol edilir, `https`'ten `http`'ye yönlendirmeler reddedilir ve bir yönlendirme kaynağın (origin) dışına çıktığında kimlik bilgisi taşıyan başlıklar düşürülür. İç hedeflere worker üzerinde `FLOWYARD_WORKER_HTTP_ALLOW_HOSTS` ve `FLOWYARD_WORKER_HTTP_ALLOW_CIDRS` ile izin verilir ([http.call destinations](docs/workflow-definition.md#httpcall-destinations-and-redirects)).
- **Limitler.** İstek gövdeleri ayrıştırılmadan önce boyutça sınırlanır, tanımlar sıkı doğrulanır (bilinmeyen alanlar reddedilir; görev, bağımlılık, kenar ve girdi boyutu için limitler vardır), `http.call` yanıtları ve zaman aşımları sınırlanır, olay akışı biletleri, aboneleri ve istemci başına kuyrukları sınırlar, beklenmeyen hatalar da iç ayrıntı vermeden genel bir `500` döner.

Yığının tamamı için bir güvenlik incelemesi yapıldı ve bulguları düzeltildi. Token'a sahip olan herkes API'nin sunduğu her şeyi yapabilir; henüz roller veya kullanıcı başına izinler yok.

## Proje durumu

| Faz | Kapsam | Durum |
|---|---|---|
| P0 | İskelet: Gradle modülleri, Vite web uygulaması, PostgreSQL'li Compose, Flyway, CI | Tamamlandı |
| P1 | Tanımlar ve çalıştırmalar: döngüleri adıyla bildiren doğrulama, sürümlenen tanımlar, çalıştırma oluşturma | Tamamlandı |
| P2 | Görev alma ve yürütme: tek ifadelik SKIP LOCKED claim, handler kaydı, fencing'li tamamlama, run satırı kilidi altında alt görev terfisi, 1.000 görev x 8 worker exactly-once testi | Tamamlandı |
| P3 | Lease'ler, yeniden denemeler, DLQ: heartbeat ile lease yenileme ve süreye dayalı kayıp tespiti, lease reaper, full-jitter backoff, yeniden kuyruğa alınabilen dead-letter kuyruğu, worker öldürme container testi | Tamamlandı |
| P4 | Canlı olay akışı (biletli `LISTEN/NOTIFY` ile SSE) ve dashboard: DAG grafiği, çalıştırmalar, görev inceleyici, iş akışları, dead-letter sayfası, tarayıcı üzerinden uçtan uca testler; ayrıca operatör token'ı ile kimlik doğrulama, çalıştırma iptali, `http.call` hedef politikası ve kısıtlı veritabanı rolleri | Tamamlandı |
| P5 | Gözlemlenebilirlik ve performans: yönetim portunda Prometheus metrikleri, istekten her göreve uzanan OpenTelemetry trace'leri, Grafana dashboard'u, iş hacmi ve kurtarma benchmark'ı, run kilidi olmadan görev tamamlama (ADR-0004) | Tamamlandı |
| Sıradaki | `NOTIFY` kaynaklı iş hacmi tavanını kaldırmak için worker transaction'larındaki `pg_notify` yerine olay outbox'ı (ADR-0005) | Tasarım aşamasında |

İsteğe bağlı yüksek erişilebilir kontrol düzlemi tamamlandı (ADR-0007): birden çok API kopyası, PostgreSQL advisory lock ile lider seçimi ve bir failover demosu ([Dağıtım notları](docs/deployment.md#several-api-replicas), `compose.ha.yml`). Diğer isteğe bağlı modüller henüz takvime alınmadı.

### Bilinen sınırlamalar

- **Tek operatör token'ı.** Kullanıcı hesapları, roller veya kullanıcı bazında denetim kaydı yok; token'a sahip olan her şeyi yapabilir (bkz. [Güvenlik notları](#güvenlik-notları)).
- **Exactly-once değil, at-least-once.** Lease'ini kaybeden ya da çalıştırması iptal edilen bir worker, bunu fark etmeden önce yan etkilere yol açmış olabilir; handler'lar idempotent olmalıdır, idempotency anahtarları da bunun için vardır.
- **Aynı anda tek lider.** API, dashboard'un proxy'sinin arkasında birden çok kopya olarak çalışabilir (`docker compose -f docker-compose.yml -f compose.ha.yml up -d --build --wait`, bkz. [Dağıtım notları](docs/deployment.md#several-api-replicas)). Lease reaper, güvenlik taraması, outbox temizliği ve veritabanı gauge'larını yalnızca PostgreSQL advisory lock ile seçilen tek kopya çalıştırır; o kopya ölürse başka biri yaklaşık bir saniyede, donarsa en geç 7 saniyede devralır ve bu arada çöken worker'ların görevlerinin geri alınması bekler. Akış biletleri ve chaos sınırları veritabanı üzerinden paylaşılır; olay numaraları kopya başınadır, bu yüzden yeniden bağlanan istemci run'ı yeniden yükler. Seçim için doğrudan bağlantı ya da session modunda bir pooler gerekir.
- **İş hacmi `NOTIFY` ile sınırlı.** Henüz olay outbox'ı yok: her claim, tamamlama ve log satırı kendi transaction'ı içinde bildirim gönderir ve PostgreSQL bildirim gönderen commit'leri sıraya sokar; bu yüzden benchmark makinesinde iş hacmi 1 ile 16 worker arasında 290-297 görev/sn civarında kalıyor ([Benchmark'lar](#benchmarklar)). Sıradaki adım bir outbox (ADR-0005, tasarım aşamasında).
- **Görev alma yoklamayla çalışır.** Worker'lar veritabanını uyarlanabilir bir aralıkla yoklar (200 ms, boştayken 2 sn'ye kadar uzar); bu yüzden boştaki worker'lar varken hazır hale gelen bir görev en fazla bir yoklama aralığı bekler.
- **Olay tekrarı (replay) yok.** Olay akışına yeniden bağlanan bir istemci `Last-Event-ID` ile kaldığı yerden devam etmez, çalıştırmayı yeniden yükler.
- **Handler'lar worker'a derlenir.** Tasarım gereği kod yükleme yoktur.

## Proje yapısı

```text
Flowyard/
├── api/                   Kontrol düzlemi: REST API, kimlik doğrulama, olay akışı, güvenlik taraması, lease reaper, Flyway migration'ları
├── worker/                Worker: claim döngüsü, heartbeat'ler, görev çalıştırıcı, handler kaydı, yerleşik handler'lar
├── common/                Ortak yürütme SQL'i, yeniden deneme politikası, backoff, lease reaper, dead letter'lar, iptal, iş akışı doğrulama
├── web/                   React dashboard (Vite, React Flow) ve Playwright uçtan uca testleri
├── examples/              Örnek iş akışı tanımları (etl-15.json)
├── scripts/               Çalışan yığın için smoke.sh, bench.sh benchmark'ı, veritabanı rollerinin kurulumu
├── observability/         OTel collector, Prometheus, Tempo ve Grafana yapılandırması ve dashboard'u
├── docs/                  API, dağıtım, yürütme modeli, tanım formatı, gözlemlenebilirlik, benchmark'lar, ADR'ler, ekran görüntüleri
├── .github/workflows/     CI: backend, web, compose smoke testi, uçtan uca testler, benchmark smoke çalıştırması
├── docker-compose.yml     PostgreSQL, api, worker ve web, ayrıca observability profili
└── build.gradle.kts       Gradle çok modüllü derleme
```

## Dokümantasyon

Belgeler İngilizcedir.

| Belge | İçerik |
|---|---|
| [docs/api.md](docs/api.md) | HTTP API: kimlik doğrulama ve biletler, REST endpoint'leri, çalıştırma iptali, olay akışı ve olayları |
| [docs/deployment.md](docs/deployment.md) | Docker Compose ile dağıtım: değiştirilmesi gereken gizli bilgiler, ağa açılma, veritabanı erişimi ve rolleri, yeniden başlatmalar |
| [docs/workflow-definition.md](docs/workflow-definition.md) | Tanım formatı, yerleşik handler'lar, `http.call` hedefleri ve yönlendirmeleri, doğrulama ve hata kodları, limitler, sürümleme, endpoint'ler, çalıştırma oluşturma |
| [docs/execution-model.md](docs/execution-model.md) | Claim, heartbeat'ler, deneme zaman aşımı, fencing, tamamlama ve terfi, yeniden deneme politikası, lease reaper, dead-letter kuyruğu, iptal, güvenlik taraması, kapanış, ayarlar, testler |
| [docs/observability.md](docs/observability.md) | `observability` profili, yönetim portları, bütün metrikler, örnek PromQL sorguları, trace yapısı, tracing'i açıp kapatma |
| [docs/benchmarks.md](docs/benchmarks.md) | İş hacmi, claim gecikmesi ve kurtarma rakamları, ADR-0004 öncesi ve sonrası, yöntem, iş hacminin worker sayısıyla neden artmadığı, çekinceler |
| [docs/adr/](docs/adr/) | Mimari karar kayıtları: [0001](docs/adr/0001-postgres-skip-locked-queue.md) görev kuyruğu olarak PostgreSQL SKIP LOCKED, [0002](docs/adr/0002-lease-fencing-tokens.md) lease'ler, heartbeat'ler ve fencing token'lar, [0003](docs/adr/0003-sse-over-websockets.md) canlı dashboard için Server-Sent Events, [0004](docs/adr/0004-completion-without-run-lock.md) run kilidi olmadan görev tamamlama |

## Katkı

Bu kişisel bir portfolyo projesidir ve şu an dışarıdan katkıya açık değildir; issue'lar ve öneriler memnuniyetle karşılanır. Çalışma düzeni: her değişiklik için bir dal, küçük ve odaklı commit'ler, birleştirmeden önce yeşil CI.

## Lisans

[MIT Lisansı](LICENSE) ile yayımlanmıştır.
