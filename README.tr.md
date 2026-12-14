<div align="center">

# Flowyard

**Birbirine bağımlı görevlerden oluşan DAG'leri bir worker havuzunda çalıştıran, tek altyapısı PostgreSQL olan, hataya dayanıklı bir iş akışı motoru: çalışma ortasında bir worker'ı öldürün; motor kaçırılan heartbeat'i fark eder, görevi geri alır ve iş akışını tamamlar.**

[English](README.md) | Türkçe

[![CI](https://github.com/ayberkaarda/Flowyard/actions/workflows/ci.yml/badge.svg)](https://github.com/ayberkaarda/Flowyard/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

<img src="docs/images/app/01-run-live.png" alt="15 görevli etl-nightly iş akışının canlı bir çalıştırmasını gösteren Flowyard dashboard'u: soldan sağa yerleştirilmiş DAG'de 8 görev başarılı, join-orders-customers çalışıyor, kalanlar bekliyor; kalan lease süresini ve idempotency anahtarını gösteren görev paneli ve süren denemeyi takip eden canlı log" width="900">

</div>

> **Yayın öncesi.** Faz 0-5 tamamlandı: döngü tespitli, sürümlenen iş akışı tanımları, çalıştırmalar, SKIP LOCKED ile görev alma döngüsü, fencing'li tamamlama ve alt görevlerin terfisi, heartbeat ile yenilenen lease'ler, lease reaper, full-jitter backoff ile yeniden denemeler, yeniden kuyruğa alınabilen dead-letter kuyruğu, canlı olay akışı ve React dashboard; operatör token'ı ile kimlik doğrulama ve çalıştırma iptali; Faz 5'te de Prometheus metrikleri, OpenTelemetry trace'leri, bir Grafana dashboard'u, bir benchmark ve run kilidi olmadan görev tamamlama. Hepsi entegrasyon, container ve tarayıcı üzerinden uçtan uca testlerle kapsanıyor. Ardından ADR-0005'teki olay outbox'ı satır başına `NOTIFY`'ın yerini aldı. Dokuz isteğe bağlı modülün tamamı da tamamlandı: YAML, TypeScript ve JSON Schema ile kod olarak iş akışı (M1), cron ve webhook tetikleyicileri (M2), dinamik fan-out/fan-in (M3), çalıştırma tekrarı ve bir düğümden yeniden çalıştırma (M4), kiracılar arasında adil zamanlama (M5), yüksek erişilebilir kontrol düzlemi (M6), kaos eylemleri (M7), HTTP worker API'si konuşan Go ile yazılmış çok dilli worker (M8) ve claim planı görünümü (M9); bkz. [Modüller](#modüller). Ayrıntılar için [Proje durumu](#proje-durumu).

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
- **Fan-out tek seferde, atomik olarak oluşur.** Bir görev bir liste döndürebilir; motor her öğe için bir alt görev ve hepsini bekleyen join görevlerini oluşturur. Alt görevler, kenarları ve `run.graph_extended` olayı, kaynak görevin fencing'li başarısıyla aynı transaction içinde yazılır; yarım genişlemiş bir ara durum yoktur. Kaybedilen bir lease, bir çökme ya da rollback geride alt görev bırakmaz; eski ve güncel lease sahibinin tamamlamaları yarışsa bile alt görevler yalnızca bir kez oluşur. Bu tamamlama önce run kilidini alır, böylece bir iptalle deadlock'a giremez; diğer bütün tamamlamalar kilitsiz kalır ([ADR-0006](docs/adr/0006-dynamic-fan-out.md), [Fan-out](#dinamik-fan-out-ve-fan-in-m3)).
- **Liderini kaybetse de ayakta kalan bir kontrol düzlemi.** İstenen sayıda API kopyası çalışabilir; PostgreSQL'de oturum düzeyinde bir advisory lock'u tutan kopya reaper'ı, güvenlik taramasını ve outbox temizliğini yürütür. Lider `SIGKILL` ile öldürüldüğünde kilit oturumuyla birlikte serbest kalır; container testinde diğer kopya 1.053 ms ve 798 ms sonra devraldı (demoda proxy üzerinden 199 ms görüldü). Donan bir lider, veritabanı oturumunu kapatmadan önce kendi saatine bakarak görevi bırakır; devir en fazla 7 sn sürer. Akış biletleri veritabanında özet (digest) olarak saklanır; bu yüzden bir bilet her kopyada geçerlidir ve yalnızca tek bir akış açar ([ADR-0007](docs/adr/0007-highly-available-control-plane.md), [Yüksek erişilebilir kontrol düzlemi](#yüksek-erişilebilir-kontrol-düzlemi-m6)).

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
- **Bütün worker'lar tek listede.** Java worker'ları ve uzak worker'lar aynı kayda bildirim yapar. Workers sayfası kaç slotun boş olduğunu, hangi worker'ın sustuğunu ve hangi handler'ların bazı worker'larda eksik olduğunu gösterir ([docs/api.md](docs/api.md#workers)).
- **Başka dillerde worker.** İsteğe bağlı bir HTTP API, worker'ların veritabanına erişmeden, iptal edilebilen kimlik bilgileriyle çalışmasını sağlar. Depoda hazır bir Go worker'ı var. Yanıtı kaybolan bir çağrıyı güvenle tekrarlar ve zincirdeki sonraki adımı normalde yoklama süresini beklemeden hemen ister ([docs/polyglot-worker.md](docs/polyglot-worker.md)).
- **Adil zamanlama.** Worker slotları kiracılar (tenant) arasında ağırlıklarına göre paylaşılır, böylece büyük bir çalıştırma diğerlerini aç bırakamaz; öncelik bir kiracının kendi işini sıralar, Scheduling sayfası havuzu kimin tuttuğunu gösterir ([docs/scheduling.md](docs/scheduling.md)).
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

## Modüller

Çekirdek motorun üzerine kurulan isteğe bağlı modüller. Her birinin kendi karar kaydı ya da belgesi var ve hiçbiri çekirdeğin garantilerini değiştirmiyor.

### Kod olarak iş akışı (M1)

Tanımlar yorum satırlı YAML ya da tipli TypeScript olarak yazılıp `sdk/ts` içindeki SDK ve `flowyard` CLI ile API'nin aldığı JSON'a derlenebilir. Derleyici bilerek katıdır: yalnızca her YAML sürümünün aynı okuduğu YAML'ı kabul eder (tırnaksız `on`, `0755` ya da `1e5` düzeltme önerisiyle reddedilir, anchor'lar ve tag'ler reddedilir, hiçbir şey genişletilmez), varsayılan eklemez ve sayıları birebir korur; bu yüzden aynı iş akışı YAML, TypeScript ya da JSON ile yazılsa da aynı sürüm olarak kaydedilir. Java modelinden üretilen bir JSON Schema editörlere tamamlama ve satır içi hata verir; `POST /workflows?dryRun=true` geri kalan her şeyi (handler'lar, sınırlar, döngüler) hiçbir şey yazmadan denetler. Her örnek üç gösterimde de var; CI hepsinin aynı JSON'a derlendiğini ve API'nin hepsini aynı sürüm olarak sakladığını kanıtlar ([ADR-0011](docs/adr/0011-workflow-as-code.md), [docs/workflow-as-code.md](docs/workflow-as-code.md)).

Dashboard'da Register sayfası JSON'un yanı sıra YAML da alır, onu tarayıcıda derler ve her reddi kendi satırında işaretler; *Check* deneme kaydını çalıştırıp kaydın iş akışını oluşturacağını, yeni bir sürüm yapacağını ya da hiçbir şeyi değiştirmeyeceğini gösterir. Workflows sayfası kayıtlı bir sürümü JSON ya da YAML olarak gösterir, kopyalar ve indirir; sayılar birebir korunur.

Deneyin: SDK'yı derleyin (`cd sdk/ts && pnpm install && pnpm build`), ardından `FLOWYARD_TOKEN=... node sdk/ts/dist/cli/main.js register examples/yaml/fanout-thumbnails.flowyard.yaml`; sonra `examples/fanout-thumbnails.json` kaydedildiğinde aynı sürüm değişmeden bildirilir.

![Register sayfası: editörde YAML olarak yazılmış bir fanout-thumbnails tanımı API'ye karşı denetlenmiş: geçti, kayıt 2. sürümü oluşturacak; API'nin saklayacağı biçim varsayılanlarla doldurulmuş olarak YAML halinde gösteriliyor](docs/images/app/17-workflow-as-code.png)

### Tetikleyiciler (M2)

Tetikleyici, bir operatörün çalıştırma uç noktasını çağırmasına gerek kalmadan çalıştırma başlatır: bir iş akışına (en son sürüme ya da sabitlenmiş bir sürüme) statik çalıştırma `params` değerleriyle bağlanan bir cron zamanlaması ya da imzalı bir webhook. Zamanlamaları lider kopya, ayarlanan IANA saat diliminde tetikler; kaçırılan çalıştırmalar için bir politika (`SKIP`, varsayılan olarak `RUN_ONCE` ya da yakalama sınırına kadar `RUN_ALL`) ve yaz saati geçişlerindeki boşluklar ile tekrarlar için sabit bir kural vardır. Webhook, operatör token'ı yerine kendi HMAC-SHA256 sırrıyla `POST /hooks/{triggerId}` üzerinden çağrılır; böylece gönderen sistem hiçbir zaman her şeyi yapabilen bir kimlik bilgisi tutmaz. Sır yalnızca bir kez gösterilir, şifreli saklanır ve 24 saatlik bir geçiş süresiyle yenilenir. Her tetikleme tetikleyici satırını kilitler ve benzersiz bir anahtarla güvenceye alınır; bu yüzden bir zamanlama dilimi ya da bir teslimat, lider değişse ya da istek yeniden denense bile en fazla bir çalıştırma başlatır.

Deneyin: cron tetikleyicileri varsayılan yığında çalışır. Webhook'lar yalnızca sırlarını şifreleyen bir anahtarla kullanılabilir; bu anahtar her API kopyasında aynı olmalıdır:

```sh
FLOWYARD_TRIGGERS_SECRET_KEY=$(openssl rand -base64 32) docker compose up -d --build --wait
```

Dashboard'da *Triggers* sayfasını açın, *New trigger*'a basın ve bir cron ya da webhook tetikleyicisi oluşturun; bir webhook'un `openssl` ya da Node.js ile nasıl çağrılacağı [Sign a webhook request](docs/triggers.md#sign-a-webhook-request) bölümünde anlatılıyor.

![Triggers sayfası: üçü etkin, biri duraklatılmış dört tetikleyici; UTC, Europe/Istanbul ve Europe/Berlin saat dilimlerinde sonraki tetiklenme zamanlarıyla cron zamanlamaları, dakikada en fazla 60 istekle sınırlı bir webhook tetikleyicisi ve her birinin son tetiklenmesi ile başlattığı çalıştırmanın bağlantısı](docs/images/app/14-triggers.png)

Cron sözdizimi, kaçırılan çalıştırmalar, saat dilimleri, imzalama, sır yenileme, sınırlar ve durum kodları: [docs/triggers.md](docs/triggers.md). Tam bir kez tetikleme, zamanlamanın liderde yürütülmesi ve webhook güvenlik modeli: [ADR-0008](docs/adr/0008-triggers.md).

### Dinamik fan-out ve fan-in (M3)

`fanOut` bloğu olan bir görev girdisi bir şablondur: kaynak görev başarılı olduğunda motor, kaynağın çıktısında `fanOut.path` konumundaki listenin her öğesi için `resize[0]`, `resize[1]`, ... anahtarlı bir alt görev oluşturur. Fan-out anahtarını `dependsOn` içinde listeleyen her görev, hepsini bekleyen ve çıktılarını sıra numarasına göre alan bir join olur. Alt görevler kaynağın başarı transaction'ı içinde oluşturulduğu için grafik tam olarak bir kez ve hiçbir zaman yarım büyümez; dashboard onları canlı ekler: 8 alt göreve kadar tek tek, daha fazlası için sayaçlı ve açılınca nokta matrisine dönüşen bir grup olarak. Limitler kayıt sırasında statik olarak kontrol edilir (`maxItems`, varsayılan olarak en fazla 1.000), böylece bir tanım bir çalıştırmayı satır ve kenar sınırlarının ötesine asla büyütemez.

Denemek için: [`examples/fanout-thumbnails.json`](examples/fanout-thumbnails.json) dosyasını (altı öğe) kaydedin ve [Hızlı başlangıç](#hızlı-başlangıç)'taki gibi bir `fanout-thumbnails` çalıştırması başlatın. [`fanout-wide-200.json`](examples/fanout-wide-200.json) grup düğümünü, [`fanout-flaky.json`](examples/fanout-flaky.json) ise ölen bir alt görevi, bloke olan join'i ve yeniden kuyruğa alma yolunu gösterir.

![Süren 200 alt görevli bir fan-out: kaynak başarılı olmuş, grup düğümü alt görevleri duruma göre renklenen bir nokta matrisiyle gösteriyor, join 200'den 36'sı gelmiş halde bekliyor, inceleyici de bir alt görevi sıra numarası, şablonu ve işlenmiş girdisiyle gösteriyor](docs/images/app/12-fan-out.png)

Sözdizimi: [Fan-out and fan-in](docs/workflow-definition.md#fan-out-and-fan-in). Tasarım, kilitleme ve denetlenen yarış senaryoları: [ADR-0006](docs/adr/0006-dynamic-fan-out.md).

### Çalıştırma tekrarı (M4)

Her çalıştırma kendi durumundaki, görevlerinin durumlarındaki her değişikliği ve her fan-out genişlemesini kaydeder; kayıt, değişikliği yapan transaction içinde loglanan, yalnızca eklemeye açık bir gelen kutusuna yazılır ve sıcak yola ek kilit, commit ya da gidiş dönüş eklemez. Yalnızca liderde çalışan bir sıralayıcı, biten transaction'ları yalnızca commit edilmiş veriye bağlı nedensel bir sırayla numaralar: bir görevin değişiklikleri tam olarak sırasıyla görünür, bir transaction asla bölünmez ve her değişiklik, bağlı olduğu değişikliklerden sonra gelir; birbiriyle ilgisiz iki değişikliğin sırası hangisinin önce commit edildiği hakkında bir şey söylemez ve kaydırıcı da bunu açıkça belirtir. Dashboard bir çalıştırmayı, hâlâ sürerken bile, grafiği üzerinde transaction transaction oynatır; oynatma, hız, klavyeyle adım adım ilerleme ve her konuma doğrudan bağlantı vardır. Durulmuş bir çalıştırmanın herhangi bir görevinde *Re-run from here*, aynı iş akışı sürümüyle yeni bir çalıştırma başlatır: seçilen görevin alt görevleri dışında başarılı olan her görevin çıktısını kopyalar, seçilen görevi ve ondan sonraki her şeyi yeniden çalıştırır, başarısız olanları da yeniden çalıştırır; istek bir `Idempotency-Key` ile idempotent'tir.

Deneyin: [Hızlı başlangıç](#hızlı-başlangıç)'taki gibi [`examples/fanout-flaky.json`](examples/fanout-flaky.json) için bir çalıştırma başlatın, açın, *Live*'ın yanındaki *Replay*'e basın ve ok tuşlarıyla adım adım ilerleyin. Çalıştırma bittiğinde bir görev seçip *Re-run from here*'a basın; yeni çalıştırmayı oluşturmadan önce hangi görevlerin kopyalanacağını, yeniden çalıştırılacağını, tekrar çalışacağını ya da düşürüleceğini görürsünüz.

![Başarısız bir thumbnails çalıştırmasının 10 değişiklikten 5.'sindeki tekrarı: resize[1] 1. denemesinde başarısız olmuş ve 2. deneme için hazır, kardeşleri çalışıyor; okuma paneli başarısız denemeyi hatasıyla, görev çekmecesi resize[1]'i o değişiklikteki haliyle gösteriyor, kaydırıcı da başarısız denemeleri işaretliyor](docs/images/app/15-replay.png)

Kaydırıcı, tuşlar, doğrudan bağlantılar, saklama süresi, yeniden çalıştırma planı, idempotency, ayarlar, metrikler ve sorun giderme: [docs/replay.md](docs/replay.md). Kayıt, sıralamanın kanıtı, sıralayıcı ve yeniden çalıştırma sözleşmesi: [ADR-0009](docs/adr/0009-run-replay.md).

### Adil zamanlama (M5)

Her çalıştırmanın bir kiracısı (varsayılan olarak iş akışı adı) ve 0 ile 9 arasında bir önceliği vardır. Bir worker'ın boş slotları olduğunda, bunları bekleyen işi olan kiracılara ağırlıklarına göre, her seferinde çalışan sayısının ağırlığına bölümü en düşük olan kiracıya olmak üzere verir; böylece 20.000 görevi aynı anda hazır yapan bir çalıştırma, başka bir kiracının 50 görevlik çalıştırmasını artık kendi arkasında bekletmez. Her claim bunu yalnızca görev satırlarından, aynı tek `SKIP LOCKED` ifadesi içinde hesaplar; dağıtıcı, paylaşılan sayaç ya da lidere bağımlılık yoktur ve kilitlenmemiş görev varken boş dönmez. Öncelik yalnızca bir kiracının kendi içindeki işi sıralar, bu yüzden bütün görevleri 9 yapmak diğer kiracılara karşı bir şey kazandırmaz. Kiracı ve öncelik başlatma isteğinde, bir tetikleyicide ya da iş akışı tanımının `scheduling` bloğunda verilir; ağırlıklar kiracı başına (1 ile 100) belirlenir. Önceden durdurma (preemption) yoktur: payının üstündeki bir kiracı, görevleri bittikçe slot kaybeder. `flowyard.worker.claim-policy=fifo` önceki claim'e döner. Dashboard'daki *Scheduling* sayfası kiracı başına çalışan slotları, her kiracının adil payıyla karşılaştırarak gösterir ve ağırlıklar yerinde düzenlenir; Grafana'da bir *Tenants* satırı vardır.

Deneyin: farklı adlı iki iş akışı başlatın, biri [`examples/fanout-wide-200.json`](examples/fanout-wide-200.json) gibi geniş bir fan-out, diğeri küçük olsun; sonra dashboard'da *Scheduling*'i açıp bir kiracının ağırlığını artırın.

![Scheduling sayfası: ağırlıkları 3, 2, 1, 1 ve 1 olan beş kiracı 8 worker slotunu paylaşıyor; yığılmış grafik 15 dakika boyunca kiracı başına çalışan görevleri, seçili kiracının adil payını kesikli çizgiyle gösteriyor; tablo her kiracının çalışan, hazır ve en eski bekleme sayılarını, gerçek payı adil paya karşı gösteren bir çubukla veriyor](docs/images/app/16-scheduling.png)

Kiracılar, öncelik, adil pay, yapılandırma, uç noktalar, metrikler, Scheduling sayfası ve sınırlar: [docs/scheduling.md](docs/scheduling.md). Claim ifadesi, sınırları ve testler: [ADR-0010](docs/adr/0010-fair-scheduling.md).

### Yüksek erişilebilir kontrol düzlemi (M6)

API birden çok kopya olarak çalışabilir. Lease reaper'ı, güvenlik taramasını, outbox temizliğini ve veritabanı gauge'larını yalnızca PostgreSQL'de oturum düzeyinde bir advisory lock'u tutan kopya yürütür; REST'i ve olay akışlarını ise her kopya, dashboard'un proxy'sinin arkasında ve sticky session olmadan sunar. Liderlik bir güvenlik argümanı değil, bir optimizasyondur: iki kopya aynı anda lider gibi davransa da reaper ve güvenlik taraması doğru çalışır, bu yüzden lider değişimi işi yalnızca geciktirir. Dashboard lideri ve her devri gösterir.

Denemek için:

```sh
docker compose -f docker-compose.yml -f compose.ha.yml up -d --build --wait
bash scripts/failover-demo.sh
```

Demo bir çalıştırma başlatır, görev tutan bir worker'ı ve ardından lider kopyayı öldürür, diğer kopyanın devralmasının ne kadar sürdüğünü yazar ve onun reaper'ı görevi geri alıp çalıştırma başarıyla bitene kadar bekler. Override dosyasıyla API'ye proxy üzerinden, http://127.0.0.1:3000/api adresinden erişilir.

![Kontrol düzlemi kartıyla Internals sayfası: epoch 7, 12:49:48'den beri lider, leader ve standby rolleriyle iki kopya ve aralarındaki son devir, dashboard'un gördüğü 0,4 saniyelik boşlukla birlikte](docs/images/app/13-control-plane.png)

Birden çok kopya için kurulum ve kurallar: [Several API replicas](docs/deployment.md#several-api-replicas), [`GET /cluster`](docs/api.md#cluster). Seçim, zamanlamalar, split brain ve ölçülen devir süreleri: [ADR-0007](docs/adr/0007-highly-available-control-plane.md).

### Kaos eylemleri (M7)

Dashboard sistemi bilerek bozabilir: bir worker'ı görevin ortasında öldürün ya da veritabanını 1 ile 15 sn arası durdurun, sonra kurtarmayı ölçülen sürelerle bir zaman çizelgesinde izleyin (son heartbeat, öldürme, lease'in dolması, geri alma, yeni claim, çalıştırmanın bitişi). Öldürme, worker'ın yokladığı tek kullanımlık bir komuttur; worker bunu kendini `kill -9` gibi durdurarak uygular. Hiçbir yerde Docker soketi kullanılmaz.

Kaos **varsayılan olarak kapalıdır**, çünkü bu eylemler tasarım gereği yıkıcıdır: kapalıyken her `/chaos/` route'u `404` döner ve kontroller gizlenir. Bir demo ve test özelliğidir, üretimde asla açılmamalıdır. Açıkken de operatör token'ı ister ve bütün kopyalar genelinde 2 sn'de en fazla bir eylem kabul eder. İki worker ile deneyin:

```sh
FLOWYARD_CHAOS_ENABLED=true docker compose up -d --build --wait --scale worker=2
```

`examples/etl-15.json` için bir çalıştırma başlatın, dashboard'da açın, *Chaos* panelinde meşgul worker'ı seçin ve *Kill worker*'a basın.

![Worker'ı öldürülen bir çalıştırmanın kaos zaman çizelgesi: son heartbeat, worker öldürüldü, lease doldu, reaper görevi geri aldı, yeniden başlayan worker görevi aldı, çalıştırma başarılı; ölü worker'ı fark etme, yeni claim ve çalıştırmanın bitişine kadar geçen sürelerle](docs/images/app/10-chaos-timeline.png)

Eylemler, ayarlar ve kötüye kullanıma karşı önlemler: [docs/chaos.md](docs/chaos.md).

### Çok dilli worker (M8)

Worker'lar HTTP ve JSON konuşan herhangi bir dilde yazılabilir. API, kendi portunda, kendi kimlik bilgileri ve kendi veritabanı havuzuyla küçük bir worker API'si sunar ve her çağrı için Java worker'ın kendi claim ve sonuç kodunu çalıştırır: aynı adil claim, aynı tamamlama işlemi, aynı yeniden deneme politikası. Durumu koruyan her şeye sunucu karar verir (lease süresi, heartbeat aralığı, deneme zaman aşımı, yeniden denemeler, bırakma sınırı, çıktı denetimleri); her görev çağrısı lease token'ıyla fencing'lenir ve görevi alan worker'a bağlıdır; uzak bir worker veritabanı kimlik bilgisi tutmaz. `worker-go/`, üçüncü taraf bağımlılığı olmayan, Go ile yazılmış bir worker'dır; `echo`, `sleep`, `fail.randomly` ve `collect` handler'larını Java davranışıyla çalıştırır ve bu davranış iki dilin de koştuğu handler vektörleriyle sabitlenmiştir. Bir uygunluk paketi; çökme, duraklatma, yinelenen tamamlama, iptal, yeniden deneme, fan-out, zaman aşımı, kapanış ve kaybolan yanıt senaryolarını yalnız Go'dan oluşan ve karma worker filolarına karşı koşar.

Log, `fail` ve `complete` çağrıları, yanıt kaybolduğunda tekrarlanabilir. Bir tamamlama başka görevleri hazır hale getirdiğinde worker onları normalde hemen ister; böylece zincirin bir adımı 207 ms yerine yaklaşık 7 ms sürer. *Workers* sayfası uzak worker'ları ve Java worker'larını birlikte listeler.

![Karma bir filonun Workers sayfası: üçü Java, üçü Go altı canlı worker ve kaybolmuş bir Java worker'ı; çubuk 29 dolu, 19 boş ve kaybolan worker'la giden 8 slotu gösteriyor, liste her worker'ın durumunu, dolu slotlarını, çalışma süresini ve son görülme zamanını veriyor, Handlers kartı da Go worker'larında http.call olmadığı konusunda uyarıyor](docs/images/app/18-workers.png)

Denemek için:

```sh
bash scripts/polyglot.sh --scale worker=0
```

Protokol, kimlik bilgileri, TLS, karma filolar ve başka bir dilde worker yazmak: [docs/polyglot-worker.md](docs/polyglot-worker.md), [ADR-0012](docs/adr/0012-polyglot-worker.md).

### Claim planı görünümü (M9)

*Internals* sayfası, worker'ın claim sorgusunu `EXPLAIN (ANALYZE, BUFFERS)` ile çalıştırır ve planı, sürelerini ve buffer sayılarını gösterir; claim'in `READY` görevler üzerindeki kısmi (partial) indeksi kullanıp kullanmadığını da söyler. Kullanıyorsa sorgu, tablo ne kadar geçmiş tutarsa tutsun yalnızca alınabilir satırlara dokunur. Ölçüm her zaman geri alınan bir transaction içinde yapılır: hiçbir şey alınmış ya da kilitli kalmaz. Aynı veri `GET /internals/claim-plan` ile de sunulur.

![Internals sayfası: claim, 1.000 hazır görevle ix_task_instance_ready kısmi indeksini kullanıyor, sıradaki görevi bulmak 0,06 ms sürüyor; claim sorgusunun yanında satır, süre ve buffer bilgileriyle plan ağacı](docs/images/app/11-claim-plan.png)

Yanıt ve güvenlik önlemleri: [Internals](docs/api.md#internals-get-internalsclaim-plan).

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

Örnek `fail.randomly` kullandığı için bazı çalıştırmalar yeniden dener, birkaçı da bir görevi dead-letter kuyruğuna düşürebilir. Çökmeden kurtulmayı görmek için daha fazla worker çalıştırın (`docker compose up --scale worker=3`) ve bir çalıştırma sürerken bunlardan birini `docker kill` ile durdurun. Bütün endpoint'ler ve olaylar [docs/api.md](docs/api.md) dosyasında listelenir. Fan-out örnekleri, kaos eylemleri, claim planı görünümü ve iki kopyalı kurulum [Modüller](#modüller) bölümünde anlatılıyor.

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

`scripts/bench.sh` PostgreSQL'i, API'yi ve worker'ları ayrı bir compose projesi olarak başlatır ve veritabanı zaman damgalarından ölçer. `echo` hiçbir iş yapmaz; bu yüzden rakamlar bir görevi koordine etmenin maliyetini gösterir. Ölçümler 14 Aralık 2026'da tek bir masaüstü makinede yapıldı (Windows üzerinde Docker Desktop, worker başına 8 slot, tek bir PostgreSQL 16 container'ı). Rakamlar üç ölçümün, ısınmış worker'larda beş ölçümün medyanıdır; kurtarma bir kez ölçüldü.

**Uzun çalıştırmalar.** Motorun gerçek hızını, worker'lar meşgulken saniyede biten görev sayısı gösterir.

| Tek çalıştırmada 8.000 görev | 1 worker | 8 worker |
|---|---:|---:|
| Varsayılan ayarlar, worker'lar yeni başlamış | 464 | 975 |
| Isınmış, 200 ms'de bir yoklayan worker'lar | 764 | 1.331 |

100.000 görev beklerken ısınmış 8 worker saniyede 1.721 göreve ulaşıyor.

**Kısa yükler.** Worker'lar boştayken gelen 2.000 görev 2-5 saniyede bitiyor. Bunun 1,8 saniyeye kadarı ilk yoklamayı beklemekle geçtiği için rakamlar ölçümden ölçüme çok oynuyor.

| Worker | Slot | Görev/sn | Görev/sn, 16 çalıştırma | Claim gecikmesi p50 / p99 (ms) |
|---:|---:|---:|---:|---:|
| 1 | 8 | 465 | 497 | 200 / 201 |
| 2 | 16 | 631 | 592 | 169 / 200 |
| 4 | 32 | 800 | 605 | 168 / 200 |
| 8 | 64 | 706 | 583 | 8 / 188 |
| 16 | 128 | 718 | 545 | 12 / 164 |

**Kurtarma.** 15 saniyelik bir görev sırasında worker öldürülüyor; lease 30 sn, heartbeat 10 sn, reaper aralığı 5 sn. Lease öldürmeden 26,6 sn sonra doluyor, görevi 28,0 sn sonra başka bir worker alıyor ve çalıştırma 43,0 sn sonra başarıyla bitiyor.

İş hacmi worker sayısıyla aynı oranda artmıyor. Her görev dört ya da beş kez commit yapıyor; tek makinede sınırı PostgreSQL'in WAL yazmaları ve işlemci belirliyor. Gerçek iş yapan görevler bu sınırın altında kalır. Eski bir ölçüme göre sekiz worker yaklaşık %45 hızlandı, tek worker yaklaşık %20 yavaşladı; bu karşılaştırma ve önceki sürümlerin rakamları [docs/benchmarks.md](docs/benchmarks.md) dosyasında.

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
- **web:** pnpm ve Node 22, önce SDK kurulup derlenir (dashboard ona bağlıdır), ardından `pnpm install --frozen-lockfile`, lint, testler ve build.
- **sdk:** Node 22.18.0 ve 24 üzerinde SDK'nın lint, tip denetimi, testleri ve build'i; ardından örneklerin YAML ve TypeScript ikizleri tip denetiminden geçer, temiz bir checkout'tan derlenir ve commit'lenmiş JSON ile karşılaştırılır.
- **smoke:** bunlardan sonra `docker compose up --wait` bütün yığını ayağa kaldırır, `scripts/smoke.sh` kontrol eder ve SDK'nın sözleşme testleri her örnek ikizini ona karşı kaydeder; ardından `polyglot` profili fan-out örneklerini yalnız Go worker'larıyla ve karma bir filoyla çalıştırır.
- **e2e:** smoke'tan sonra yığın yeniden başlatılır ve Playwright testleri ona karşı headless Chromium ile çalışır: canlı güncellemeler ve gecikme ölçümüyle başarıyla biten bir çalıştırma, reddedilen bir döngü ve iptal edilen bir çalıştırma.
- **worker-go:** Go worker'ı: `gofmt`, `go vet`, race testleri, `govulncheck`, üçüncü taraf modül içermeyen bir modül grafiği, statik derleme.
- **conformance:** protokol uygunluk senaryoları, yalnız Go'dan oluşan ve karma filolarla (yalnız Java filosu gecelik `conformance-nightly` workflow'unda).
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
| Outbox | Worker transaction'larındaki `pg_notify` yerine olay outbox'ı; `NOTIFY` kaynaklı iş hacmi tavanını kaldırdı (ADR-0005) | Tamamlandı |

İsteğe bağlı modüller ([Modüller](#modüller)):

| Modül | Kapsam | Durum |
|---|---|---|
| M2 | Tetikleyiciler: çalıştırma başlatan, kaçırılan çalıştırma politikalı cron zamanlamaları ve imzalı webhook'lar; her zamanlama dilimi ya da teslimat için en fazla bir çalıştırma (ADR-0008, [docs/triggers.md](docs/triggers.md)) | Tamamlandı |
| M3 | Dinamik fan-out/fan-in: bir görevin çıktısından, onun başarı transaction'ı içinde oluşturulan alt görevler, fan-in verisi alan join'ler, grafiğin canlı büyümesi (ADR-0006) | Tamamlandı |
| M4 | Çalıştırma tekrarı: nedensel sırada çalıştırma başına bir geçmiş, süren ve bitmiş çalıştırmaları oynatan bir kaydırıcı ve yukarı akış çıktılarını yeniden kullanan, herhangi bir görevden idempotent yeniden çalıştırma (ADR-0009, [docs/replay.md](docs/replay.md)) | Tamamlandı |
| M5 | Adil zamanlama: worker slotlarının kiracı başına ağırlıklı adil paylaşımı, kiracı içinde öncelik, Scheduling sayfası ve adalet grafiği (ADR-0010, [docs/scheduling.md](docs/scheduling.md)) | Tamamlandı |
| M6 | Yüksek erişilebilir kontrol düzlemi: birden çok API kopyası, PostgreSQL advisory lock ile lider seçimi, kopyalar arasında paylaşılan akış biletleri, failover demosu (ADR-0007) | Tamamlandı |
| M7 | Kaos eylemleri: dashboard'dan bir worker'ı öldürmek ya da veritabanını durdurmak, kurtarma zaman çizelgesi ([docs/chaos.md](docs/chaos.md)) | Tamamlandı |
| M9 | Claim planı görünümü: Internals sayfasında claim sorgusunun `EXPLAIN ANALYZE` çıktısı | Tamamlandı |
| M1 | Kod olarak iş akışı: JSON tanımına derlenen katı bir YAML profili ve TypeScript builder, Java modelinden üretilen bir JSON Schema, `flowyard` CLI, deneme kaydı (dry run) ve dashboard'un Register ve Workflows sayfalarında Check ile YAML (ADR-0011, [docs/workflow-as-code.md](docs/workflow-as-code.md)) | Tamamlandı |
| M8 | Çok dilli worker: kendi portunda worker kimlik bilgileriyle çalışan ve Java worker'ın claim ve sonuç kodunu kullanan bir HTTP worker API'si; `echo`, `sleep`, `fail.randomly` ve `collect` çalıştıran bir Go worker'ı; paylaşılan handler vektörleri ve yalnız Go ile karma filolara karşı koşan bir protokol uygunluk paketi (ADR-0012, [docs/polyglot-worker.md](docs/polyglot-worker.md)) | Tamamlandı |

### Bilinen sınırlamalar

- **Tek operatör token'ı.** Kullanıcı hesapları, roller veya kullanıcı bazında denetim kaydı yok; token'a sahip olan her şeyi yapabilir (bkz. [Güvenlik notları](#güvenlik-notları)).
- **Exactly-once değil, at-least-once.** Lease'ini kaybeden ya da çalıştırması iptal edilen bir worker, bunu fark etmeden önce yan etkilere yol açmış olabilir; handler'lar idempotent olmalıdır, idempotency anahtarları da bunun için vardır.
- **Lider değişiminde kısa bir boşluk kalır.** Birden çok API kopyasıyla, lider değişirken çöken worker'ların görevlerinin geri alınması bekler: lider ölürse yaklaşık bir saniye, donarsa en fazla 7 sn. Seçim için doğrudan bağlantı ya da session modunda bir pooler gerekir; HA override dosyası da Docker Compose 2.24 veya üstünü ister (`ports: !reset []`) ([Several API replicas](docs/deployment.md#several-api-replicas)).
- **Fan-out'ta hata toleransı ve iç içe fan-out yok.** Bir join ancak bütün alt görevler başarılı olduğunda çalışır; tek bir ölü alt görev, yeniden kuyruğa alınana kadar çalıştırmayı başarısız kılar. Bir fan-out başka bir fan-out'tan beslenemez ve kaynağından başka ebeveyni olamaz ([ADR-0006](docs/adr/0006-dynamic-fan-out.md)).
- **Kaos demo düzeyinde.** Yerel bir yığın için düşünüldü: API ve worker'lar aynı veritabanı rolünü paylaşır, bu yüzden uygulamanın veritabanı kimlik bilgilerine sahip biri token ve hız sınırı olmadan bir worker'ı durdurma komutu sıraya koyabilir. Demolar dışında kapalı tutun ([Abuse resistance](docs/chaos.md#abuse-resistance)).
- **İş hacmini commit'ler sınırlar.** Her görev dört ya da beş kez senkron commit yapar; bu yüzden benchmark makinesinde uzun çalıştırmalar, worker sayısına ve ayarlarına göre yaklaşık 450 ile 1.300 görev/sn arasında kalır ([docs/benchmarks.md](docs/benchmarks.md)).
- **Görev alma yoklamayla çalışır.** Worker'lar veritabanını uyarlanabilir bir aralıkla yoklar (200 ms, boştayken 2 sn'ye kadar uzar); bu yüzden bütün worker'lar boştayken hazır hale gelen bir görev en fazla bir yoklama aralığı bekler. Go worker'ı, kendi tamamlamasıyla hazır olan görevlerde bu beklemeyi atlar; Java worker'ı atlamaz.
- **Olay tekrarı (replay) yok.** Olay akışına yeniden bağlanan bir istemci `Last-Event-ID` ile kaldığı yerden devam etmez, çalıştırmayı yeniden yükler.
- **Handler'lar worker'a derlenir.** Tasarım gereği kod yükleme yoktur.

## Proje yapısı

```text
Flowyard/
├── api/                   Kontrol düzlemi: REST API, kimlik doğrulama, olay akışı, güvenlik taraması, lease reaper, Flyway migration'ları
├── worker/                Worker: claim döngüsü, heartbeat'ler, görev çalıştırıcı, handler kaydı, yerleşik handler'lar
├── common/                Ortak yürütme SQL'i, yeniden deneme politikası, backoff, lease reaper, dead letter'lar, iptal, iş akışı doğrulama
├── web/                   React dashboard (Vite, React Flow) ve Playwright uçtan uca testleri
├── examples/              JSON örnek iş akışı tanımları, YAML (yaml/) ve TypeScript (ts/) ikizleriyle
├── sdk/ts/                TypeScript SDK ve flowyard CLI: YAML profili, builder, birebir JSON modeli
├── worker-go/             Worker API'sini konuşan Go worker'ı: claim döngüsü, denetçi, dört handler, metrikler
├── conformance/           Protokol uygunluk senaryoları ve Java ile Go worker'larının paylaştığı handler vektörleri
├── schema/                Bir tanımın JSON Schema'sı (üretilir), worker API'sinin OpenAPI belgesi ve uygunluk derlemleri
├── scripts/               Çalışan yığın için smoke.sh, bench.sh benchmark'ı, failover-demo.sh, veritabanı rollerinin kurulumu
├── observability/         OTel collector, Prometheus, Tempo ve Grafana yapılandırması ve dashboard'u
├── docs/                  API, dağıtım, yürütme modeli, tanım formatı, gözlemlenebilirlik, benchmark'lar, kaos, ADR'ler, ekran görüntüleri
├── .github/workflows/     CI: backend, web, SDK, compose smoke ve sözleşme testleri, uçtan uca testler, benchmark smoke çalıştırması
├── docker-compose.yml     PostgreSQL, api, worker ve web, ayrıca observability profili
├── compose.ha.yml         İki API kopyası ve iki worker için override dosyası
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
| [docs/adr/](docs/adr/) | Mimari karar kayıtları: [0001](docs/adr/0001-postgres-skip-locked-queue.md) görev kuyruğu olarak PostgreSQL SKIP LOCKED, [0002](docs/adr/0002-lease-fencing-tokens.md) lease'ler, heartbeat'ler ve fencing token'lar, [0003](docs/adr/0003-sse-over-websockets.md) canlı dashboard için Server-Sent Events, [0004](docs/adr/0004-completion-without-run-lock.md) run kilidi olmadan görev tamamlama, [0005](docs/adr/0005-event-delivery-without-per-row-notify.md) satır başına `NOTIFY` olmadan olay teslimi, [0006](docs/adr/0006-dynamic-fan-out.md) dinamik fan-out ve fan-in, [0007](docs/adr/0007-highly-available-control-plane.md) yüksek erişilebilir kontrol düzlemi, [0008](docs/adr/0008-triggers.md) cron ve webhook tetikleyicileri, [0009](docs/adr/0009-run-replay.md) çalıştırma tekrarı ve bir düğümden yeniden çalıştırma, [0010](docs/adr/0010-fair-scheduling.md) tenant'lar arasında adil zamanlama, [0011](docs/adr/0011-workflow-as-code.md) kod olarak iş akışı, [0012](docs/adr/0012-polyglot-worker.md) çok dilli worker |
| [docs/chaos.md](docs/chaos.md) | Kaos eylemleri: açma, worker öldürme ve veritabanını durdurma, olaylar ve zaman çizelgesi, kötüye kullanıma karşı önlemler, ayarlar, testler |
| [docs/triggers.md](docs/triggers.md) | Cron ve webhook tetikleyicileri: cron sözdizimi, kaçırılan çalıştırma politikaları, saat dilimleri ve yaz saati, webhook eşlemeleri ve imzalama, sır ve şifreleme anahtarı yenileme, sınırlar, durum kodları |
| [docs/replay.md](docs/replay.md) | Çalıştırma tekrarı ve bir düğümden yeniden çalıştırma: neyin kaydedildiği, sıranın anlamı, süren ve durulmuş çalıştırmalar, kaydırıcı, tuşlar ve doğrudan bağlantılar, saklama süresi ve kesme, yeniden çalıştırma planı, idempotency, sınırlar, ayarlar, metrikler, sorun giderme |
| [docs/workflow-as-code.md](docs/workflow-as-code.md) | Kod olarak iş akışı: YAML profili ve neleri reddettiği, TypeScript builder, `flowyard` CLI ve çıkış kodları, editör desteği, CI'dan kayıt |
| [docs/polyglot-worker.md](docs/polyglot-worker.md) | Çok dilli worker: worker API'si ve protokolü, worker kimlik bilgileri ve rotasyonu, TLS ve ağ yerleşimi, karma filolar ve handler kümesi, başka bir dilde worker yazmak, uygunluk paketi, Go worker'ının ayarları |
| [docs/scheduling.md](docs/scheduling.md) | Adil zamanlama: kiracılar, öncelik ve ağırlıklar, adil payın işleyişi, kiracı içinde öncelik, ayarlar ve `fifo` politikası, uç noktalar, metrikler ve Grafana Tenants satırı, Scheduling sayfası, sınırlar |

## Katkı

Bu kişisel bir portfolyo projesidir ve şu an dışarıdan katkıya açık değildir; issue'lar ve öneriler memnuniyetle karşılanır. Çalışma düzeni: her değişiklik için bir dal, küçük ve odaklı commit'ler, birleştirmeden önce yeşil CI.

## Lisans

[MIT Lisansı](LICENSE) ile yayımlanmıştır.
