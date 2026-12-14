# FileForge — vývojářská dokumentace

Dokumentace **pro vývojáře a údržbáře samotné knihovny**, ne pro její konzumenty.

- Jste-li konzument (chcete knihovnu použít ve své aplikaci) → [README.md](README.md).
- Migrujete-li z `1.0.x` → [MIGRATION-2.0.md](MIGRATION-2.0.md).
- Zajímá-li vás, *proč* má knihovna tuto podobu → `ANALYSIS.md` (architektonický
  přehled `1.0.0` a návrh cílového stavu, podle kterého byla `2.0.0` postavena).

**Hledáte něco konkrétního?**

- Neznámý pojem (SPI, bean, presigned URL, magic bytes…) → [slovníček, sekce 20](#20-slovníček-pojmů)
- Co dělá konkrétní funkce → [referenční přehled, sekce 21](#21-referenční-přehled-funkcí--polopaticky)
- Jak archivovat místo mazání → [recept v sekci 18](#archivovat-místo-mazání)

Verze popisovaného stavu: **3.0.0**, kompilováno Kotlinem `2.3.21` (binárka cílí na Kotlin `2.1`, takže ji použije projekt na Kotlinu 2.1 a novějším), JVM 21, AWS SDK v2,
Spring Boot `3.5.6`. Jeden Gradle modul, 33 produkčních souborů, 314 testů.

Novinka `3.0.0`: druhý dodávaný backend, **filesystem** (`fileforge.provider: filesystem`),
viz [sekce 11a](#11a-internalfilesystem--filesystem-backend). Pro stávající S3
konzumenty se nemění nic.

---

## Obsah

1. [Architektura v kostce](#1-architektura-v-kostce)
2. [Invarianty — co nesmí přestat platit](#2-invarianty--co-nesmí-přestat-platit)
3. [Tok dat při `store()`](#3-tok-dat-při-store)
4. [Struktura repozitáře](#4-struktura-repozitáře)
5. [Veřejné API — kořenový balíček](#5-veřejné-api--kořenový-balíček)
6. [`model/` — datové typy](#6-model--datové-typy)
7. [`spi/` — rozšiřovací body](#7-spi--rozšiřovací-body)
8. [`validation/` — politika obsahu](#8-validation--politika-obsahu)
9. [`naming/` — generování klíčů](#9-naming--generování-klíčů)
10. [`internal/` — neveřejné vnitřnosti](#10-internal--neveřejné-vnitřnosti)
11. [`internal/s3/` — S3 backend](#11-internals3--s3-backend)
11a. [`internal/filesystem/` — filesystem backend](#11a-internalfilesystem--filesystem-backend)
12. [`exception/` — hierarchie chyb](#12-exception--hierarchie-chyb)
13. [`autoconfigure/` — Spring wiring](#13-autoconfigure--spring-wiring)
14. [`web/` — volitelná Spring MVC integrace](#14-web--volitelná-spring-mvc-integrace)
15. [`resources/` — kontrakt starteru](#15-resources--kontrakt-starteru)
16. [Testy — co která třída chrání](#16-testy--co-která-třída-chrání)
17. [Build — `build.gradle.kts` po částech](#17-build--buildgradlekts-po-částech)
18. [Časté úkoly](#18-časté-úkoly)
19. [Pasti a známé nedodělky](#19-pasti-a-známé-nedodělky)
20. [Slovníček pojmů](#20-slovníček-pojmů)
21. [Referenční přehled funkcí — polopaticky](#21-referenční-přehled-funkcí--polopaticky)

---

## 1. Architektura v kostce

Celý návrh stojí na **jednom rozdělení**: to, co konzument volá, a to, co
implementuje backend, jsou **dva různé typy**.

```
          FileStorage                 <- jediný bean, který konzument injektuje
               |
        DefaultFileStorage            <- sanitizace -> načtení -> validace
               |                         -> generování klíče -> delegace
               |-- FileValidator         storage-agnostická politika, VŽDY aplikovaná
               |-- ObjectKeyGenerator    storage-agnostické pojmenování, vyměnitelné
               \-- StorageBackend        úzké SPI: pracuje jen s PŘESNÝMI klíči
                        |
                        |-- S3StorageBackend          (internal, provider "s3")
                        \-- FilesystemStorageBackend  (internal, provider "filesystem")
```

Proč to takhle: v `1.0.0` byl `FileStorageService` zároveň „co injektuji“
i „co implementuje backend“. Z toho plynulo všechno ostatní špatné —
generování klíčů bylo uvězněné v S3 třídě (druhý backend by ho musel
zkopírovat) a validace nemohla být povinná, protože mezi volajícím
a backendem nebyla žádná vrstva.

Dvě rozhraní místo jednoho tady **není over-engineering**. Je to přesně to, co
umožňuje, aby současně platilo:

- backend je volitelný konfigurací, bez zásahu do kódu konzumenta,
- validace je nepodmíněná a nedá se obejít.

`StorageBackend` je úmyslně **hloupý**: `put` / `get` / `head` / `exists` /
`delete` / `deleteAll` / `list` / `presignGet` nad **přesnými** klíči. Žádná
validace, žádné pojmenování, žádná politika. Přidání filesystem nebo Azure
backendu znamená implementovat těchto 8 metod —
referenční ukázkou je `InMemoryStorageBackend` v testech (124 řádků včetně
KDoc).

---

## 2. Invarianty — co nesmí přestat platit

Toto je nejdůležitější sekce dokumentu. Každý z těchto bodů řeší konkrétní
defekt verze `1.0.0` a každý je krytý testem. Pokud refaktorujete, ověřte, že
ani jeden nepadl.

| # | Invariant | Kde se vynucuje | Kdo to hlídá |
|---|---|---|---|
| I1 | **Neexistuje cesta, která zapíše nevalidovaný obsah.** Validace je uvnitř `store()`, ne vedle něj. | `DefaultFileStorage.store()` | `DefaultFileStorageTest.ValidationIsUnconditional` |
| I2 | **Velikost se měří, nevěří se jí.** Délka od volajícího je jen nápověda. | `resolveContent()` | `DefaultFileStorageTest.SizeIsMeasuredNotTrusted` |
| I3 | **Single-pass stream se čte právě jednou** a knihovna ho zavře. | `ContentSource.Stream` + `resolveContent()` | `…should consume a single-pass stream exactly once` |
| I4 | **Klíč se generuje, nikdy nepřebírá z uploadu.** Nepřátelské jméno neovlivní, kam objekt padne. | `ObjectKeyGenerator` + `FileNames.sanitize` | `…should sanitize a traversing file name before it reaches the backend` |
| I5 | **Žádný typ AWS SDK neuteče přes abstrakci.** Chytá se `SdkException`, ne jen `S3Exception`. | `S3StorageBackend.call()` | `S3StorageBackendTest.Putting` |
| I6 | **Knihovna nepublikuje genericky typované beany, které vlastní** (`S3Client`, `S3Presigner`). | `S3StorageAutoConfiguration` | `…should not publish S3Client or S3Presigner beans` |
| I7 | **`list()` je vždy stránkovaný** a nikdy nematerializuje celý bucket. | `StorageBackend.list` bez defaultů | `S3StorageBackendTest.Listing` |
| I8 | **SPI nemá defaultní argumenty** (žádné `DefaultImpls`, které by dědil každý backend). | `spi/StorageBackend.kt` | audit v `ANALYSIS.md` |
| I9 | **Konfigurační metadata nesmí odplout od properties tříd.** | ruční JSON + reflexní test | `ConfigurationMetadataTest` |
| I10 | **Selhání startu je čitelné** a jmenuje konkrétní konfigurační klíč. | `init { require(...) }` v properties | `…should fail fast with a readable message…` |
| I11 | **Pod klíčem nikdy neleží částečný soubor.** Zápis jde do `.fileforge/tmp/`, `fsync`, pak atomický `move`; selhání po cestě uklidí temp soubor. | `FilesystemStorageBackend.put()` | `FilesystemStorageBackendTest.FailedWrites` |
| I12 | **Žádná cesta mimo root.** Klíč se validuje po segmentech, normalizovaná cesta musí zůstat pod rootem a symlinky se ven z rootu nenásledují. | `FilesystemStorageBackend.validateKey()`, `checkInsideRoot()`, `createDirectories()` | `FilesystemStorageBackendTest.Keys`, `…SymbolicLinks` |
| I13 | **`.fileforge/` pod rootem je rezervované.** Žádný klíč ho nepojmenuje a žádný výpis ho neukáže. | `validateKey()`, `KeyListing.sortedEntries()` | `…should never list the reserved folder`, tabulka nepovolených klíčů |
| I14 | **Všechny backendy se chovají stejně.** Pořadí výpisu, prefix jako řetězec, stránkování i s delimiterem, idempotentní mazání. | `StorageBackend` KDoc | `StorageBackendContractTest` proti in-memory, filesystem i S3 |

---

## 3. Tok dat při `store()`

Nejdůležitější cesta v celé knihovně. Pořadí kroků není libovolné.

```
store(FileUpload)
  │
  1. FileNames.sanitize(upload.fileName)
  │      └─ InvalidFileNameException, když nezbyde nic použitelného
  │
  2. rozřešení profilu (upload.profile)
  │      └─ UnknownStorageProfileException, když profil není nakonfigurovaný
  │      └─ určí effectiveMaxSize, effectiveValidator, folder
  │
  3. resolveContent(content, effectiveMaxSize, inMemoryThreshold, tempDir)
  │      ├─ Bytes     -> použije se na místě
  │      ├─ LocalFile -> použije se na místě (Files.size)
  │      └─ Stream    -> buffer v paměti, nad limitem spill na disk
  │      └─ FileSizeExceededException UŽ TADY (čtení se přeruší)
  │      => výsledek má PRAVDIVOU velikost + prvních 64 bajtů (head)
  │
  4. contentType = deklarovaný (normalizovaný) ?: detekce z head + přípony
  │
  5. validator.validate(FileCandidate(fileName, contentType, size, head))
  │      └─ FileSizeExceededException / UnsupportedFileTypeException
  │      └─ ContentMismatchException
  │
  6. key = keyGenerator.generate(ObjectKeyRequest(fileName, folder, contentType))
  │
  7. backend.put(BackendPutRequest(key, stream, size, contentType, fileName, metadata))
  │      └─ nad 5 GiB automaticky multipart upload
  │
  8. StoredFile(key, fileName, contentType, size, checksum, storedAt)
```

**Proč krok 3 předchází kroku 5:** validace potřebuje skutečnou velikost
a skutečné hlavičkové bajty. V `1.0.0` šla deklarovaná `contentLength` přímo do
`RequestBody.fromInputStream`, které přečte právě tolik bajtů — volající mohl
deklarovat `5` a limit velikosti tím kompletně obejít.

**Proč krok 3 hlídá limit sám:** kdyby ho hlídala jen validace v kroku 5,
museli bychom nejprve nabufferovat celý nepřátelský upload a teprve pak ho
odmítnout. `bufferStream()` proto čtení přeruší, jakmile limit přeteče.

**Proč se `fileName` posílá zvlášť do `put()`:** je to explicitní starost
backendu. S3 user metadata cestují v HTTP hlavičkách a neunesou neASCII, takže
backend jméno URL-enkóduje sám — obecná `metadata` mapa konzumenta zůstane
nedotčená.

---

## 4. Struktura repozitáře

```
fileforge/
├── build.gradle.kts                 149 ř. — jediný build skript
├── settings.gradle.kts                4 ř.
├── gradle.properties                  1 ř. — kotlin.code.style=official
├── README.md                        313 ř. — dokumentace pro KONZUMENTY
├── MIGRATION-2.0.md                 213 ř. — přechod z 1.0.x
├── DOKUMENTACE-VYVOJARE.md                — tento dokument
├── ANALYSIS.md                            — architektonický přehled + plán (netrackovaný)
├── assignment/library_prompt.md     169 ř. — původní zadání (historický kontext)
├── .github/workflows/publish.yml     36 ř. — publikace na Maven Central
├── src/main/kotlin/net/mimochodek/fileforge/
│   ├── FileStorage.kt               152 ř. — VEŘEJNÉ API
│   ├── DefaultFileStorage.kt        176 ř. — pipeline
│   ├── StorageProfile.kt             29 ř. — rozřešený profil
│   ├── model/                             — datové typy (6 souborů)
│   ├── spi/                               — rozšiřovací body (3 soubory)
│   ├── validation/                        — politika obsahu (5 souborů)
│   ├── naming/                            — generování klíčů (1 soubor)
│   ├── internal/                          — vnitřnosti (1 soubor)
│   │   ├── s3/                            — S3 backend (2 soubory)
│   │   └── filesystem/                    — filesystem backend (2 soubory)
│   ├── exception/                         — hierarchie chyb (1 soubor)
│   ├── autoconfigure/                     — Spring wiring (7 souborů)
│   └── web/                               — volitelná MVC integrace (2 soubory)
├── src/main/resources/META-INF/
│   ├── spring-configuration-metadata.json 250 ř.
│   └── spring/…AutoConfiguration.imports    4 ř.
└── src/test/kotlin/net/mimochodek/fileforge/   — 28 souborů, 314 testů
```

### Konvence balíčků

| Balíček | Význam pro vývojáře |
|---|---|
| kořen | To, co konzument vidí jako první: `FileStorage`, jeho implementace, `StorageProfile`. |
| `model/` | Čistá data. Bez závislosti na Springu i na AWS. |
| `spi/` | **Stabilní kontrakt pro implementátory backendů.** Změna tady je breaking change pro každý cizí backend. Žádné defaultní argumenty. |
| `validation/`, `naming/` | Veřejné, vyměnitelné implementace politiky. Storage-agnostické. |
| `internal/` | Kotlinovské `internal`. Konzument to nevidí; v testech ano (Gradle asociuje test s main). |

> **Proč se jméno souboru nesanitizuje, ani neinjektuje**
>
> Knihovna z dodaného jména bere **jen příponu**. Klíč se generuje a jméno se
> nikde neukládá, takže není co sanitizovat a není ani co konfigurovat.
>
> Dříve tu sanitizace byla se zdůvodněním „je to bezpečnostní invariant, nesmí
> jít přepsat". To neobstálo: kdo by ji přepsal, je autor konzumující aplikace,
> tedy ten, koho chrání. A `ObjectKeyGenerator`, který rozhoduje o tom, co do
> klíče skutečně půjde, vyměnitelný vždycky byl — zamykala se tedy méně
> nebezpečná strana.
>
> Skutečné ostří má jen přípona, a tu si od té doby hlídá `extensionOf` sama.
> Zbytek jména už knihovnou neprochází vůbec.
>
> **Důsledek pro konzumenta:** chce-li aplikace zobrazovat jméno, pod kterým
> uživatel soubor nahrál, musí si ho uložit vedle klíče. Je to tak správně —
> je to aplikační data jako kdokoli jiný ve stejném řádku, držet je na dvou
> místech zve k rozejití, a čtení z úložiště stojí požadavek. Výpis padesáti
> příloh by byl padesát round-tripů za něco, co už jeden `SELECT` přinesl.

---

## 5. Veřejné API — kořenový balíček

### `FileStorage.kt` (131 ř.)

**Rozhraní, které konzument injektuje.** Jediný typ, který je opravdu nutné
znát, aby se knihovna dala použít.

9 členů ve čtyřech skupinách:

| Skupina | Metody |
|---|---|
| zápis | `store(FileUpload)` — jediná cesta dovnitř |
| čtení | `read(key) { }`, `readBytes(key)`, `metadata(key)` |
| správa | `exists`, `delete`, `deleteAll`, `list` |
| odkazy | `downloadUrl(key, ttl, downloadAs)` |

**Co tu záměrně není.** `store(fileName, bytes, …)` dělal z paměťově náročné
volby tu pohodlnou. `read(key)` bez lambdy vracel otevřenou konexi, kterou
někdo dřív nebo později zapomene zavřít. `copy`/`move` přesouvaly objekt, což
je na S3 plná serverová kopie plus mazání, není to atomické a mění to klíč
uložený v databázi konzumenta — archivace patří do relační databáze jako
příznak. `uploadUrl` obcházel celou validaci, kvůli které knihovna existuje.

Companion object drží `DEFAULT_TTL` (15 minut) a `DEFAULT_PAGE_SIZE` (1000).

**Pozor na rozdíl proti SPI:** tady **defaultní argumenty chceme** — jsou to
právě ony, co dělá API ergonomickým (`storage.downloadUrl(key)`).
`ANALYSIS.md` kritizuje defaulty na rozhraní kvůli generovanému
`DefaultImpls`, ale to platí pro **rozšiřovací bod**. `FileStorage` není
rozšiřovací bod — tím je `StorageBackend`, a ten defaulty nemá.

**Při editaci:** každá změna signatury tady je breaking change pro konzumenty.
Přidáváte-li metodu, přidejte ji i do `DefaultFileStorage` (implementuje
rozhraní, kompilátor si to vynutí) a zvažte, jestli potřebuje nový řádek v SPI.

### `DefaultFileStorage.kt` (147 ř.)

**Pipeline `sanitizace → načtení → validace → klíč → delegace`.** Jediná
implementace `FileStorage`, kterou knihovna dodává.

Konstruktor (8 parametrů, 4 s defaulty):

```kotlin
DefaultFileStorage(
    backend: StorageBackend,            // kam se zapisuje
    keyGenerator: ObjectKeyGenerator,   // jak se jmenují klíče
    validator: FileValidator,           // globální politika
    maxFileSize: Long,                  // globální limit v bajtech
    inMemoryThreshold: Long = 1 MiB,    // nad tím spill na disk
    tempDir: Path? = null,              // kam spillovat
    profiles: Map<String, StorageProfile> = emptyMap(),
    clock: Clock = Clock.systemUTC(),   // injektovaný kvůli testovatelnosti
)
```

Vše nad `backend` je společné pro **všechny** backendy — proto je nový backend
jen hrst triviálních metod a proto se validace nedá vynechat.

Čtení je jen ve scoped variantě: `read` předá otevřený objekt lambdě a pak ho
zavře, i když lambda vyhodí výjimku. Nescoped varianta neexistuje — vracet
otevřenou konexi je pozvánka k jejímu úniku.

### `StorageProfile.kt` (29 ř.)

**Rozřešený profil** — runtime podoba jedné položky `fileforge.profiles.<jméno>`.

```kotlin
public class StorageProfile(
    public val folder: String = "",
    public val validator: FileValidator? = null,   // null => globální validátor
    public val maxFileSize: Long? = null,          // null => globální limit
)
```

`maxFileSize` je tu **zvlášť** od `validator` záměrně: nejen se jím validuje,
ale i **omezuje, kolik se ze streamu přečte** předtím, než se upload vzdá.
Kdyby byl schovaný jen ve validátoru, globální limit by pustil nabufferování
celé zásilky a teprve pak by ji menší limit profilu odmítl.

`validator == null` znamená „profil politiku nepřepisuje“ — a tím se zachová
i konzumentův vlastní `FileValidator` bean pro uploady, které profil jmenují.

---

## 6. `model/` — datové typy

Čistá data. **Žádná závislost na Springu ani na AWS SDK** — proto je model
použitelný i v backendu, který o S3 nic neví.

### `ContentSource.kt` (40 ř.)

`sealed interface` se třemi implementacemi — bajty, které chce volající uložit,
v té podobě, v jaké je zrovna má:

| Varianta | Kdy | Jak se zpracuje |
|---|---|---|
| `Bytes(value)` | data v paměti | použijí se na místě, nekopírují se |
| `Stream(stream, length?)` | socket, servlet body, HTTP | nabufferuje se; `length` je **jen nápověda** |
| `LocalFile(path)` | soubor na disku | použije se na místě, velikost z `Files.size` |

`companion object` má přetížené `of(...)` pro pohodlí z Javy (`@JvmOverloads`
na variantě se streamem).

**Kontrakt:** stream se konzumuje **jednou** a knihovna ho **zavře**.
`length` se nikdy nepoužije k vynucení limitu.

### `FileUpload.kt` (25 ř.)

`data class` — vše, co je potřeba k uložení jednoho souboru: `fileName`,
`content`, `contentType?`, `folder`, `metadata`, `profile?`.

`contentType = null` znamená „detekuj“. Prázdný `folder` znamená kořen bucketu
nebo folder profilu, je-li profil jmenovaný.

> `data class` s `ByteArray`/`InputStream` uvnitř → `equals` je fakticky
> identita. Pro `FileUpload` je rovnost bezvýznamná, `copy()` a pojmenované
> argumenty se ale vyplatí.

### `StoredFile.kt` (23 ř.)

**Výsledek zápisu** — `key`, `fileName`, `contentType`, `size`, `checksum?`,
`storedAt`.

Toto je odpověď na jeden z nejdražších defektů `1.0.0`: `upload()` vracel
prostý `String` a každý konzument si zbytek dopočítával a přeplumboval ručně,
v každém projektu. `size` je **skutečně zapsaný počet bajtů**, ne tvrzení
volajícího.

### `FileMetadata.kt` (18 ř.)

Metadata bez přenosu obsahu — to, co potřebuje HTTP odpověď na hlavičky.
Obsahuje `fileName?` (původní jméno, bylo-li při uploadu zaznamenáno), a mapu
`metadata` **už bez** rezervovaných položek knihovny.

### `FileContent.kt` (22 ř.)

`Closeable`: `metadata` + `stream`. Drží prostředek backendu (u S3 poolovanou
HTTP konexi) a **musí se zavřít**. Proto existuje `read(key) { }` — varianta,
která zavřít zapomenout nedovolí.

### `FilePage.kt` (22 ř.)

`keys`, `nextPageToken?`, `commonPrefixes`, + vypočítané `hasMore`.

`commonPrefixes` se plní jen při `list(..., delimiter = "/")` — jsou to
„podsložky“ dotazovaného prefixu.

---

## 7. `spi/` — rozšiřovací body

> **Nejcitlivější balíček v repozitáři.** Změna signatury tady rozbije každý
> cizí backend. Nepřidávejte sem defaultní argumenty (viz I8).

### `StorageBackend.kt` (104 ř.)

SPI, které implementuje backend. Kromě 8 metod obsahuje i dva pomocné typy:

```kotlin
public class BackendPutRequest(
    key, content, contentLength, contentType, fileName?, metadata,
)
public class BackendPutResult(size, checksum?)
```

`contentLength` je v tomto bodě **pravdivá** — vrstva nad tím ji už zjistila.

Povinnosti implementace, které kompilátor nevynutí:

1. Přeložit chyby backendu do hierarchie `exception/`. **Žádný vlastní typ
   nesmí uniknout přes rozhraní.**
2. Perzistovat `fileName` tak, aby ho `FileMetadata.fileName` přečetl
   nezměněné — včetně enkódování, pokud ho přenosová vrstva vyžaduje.
3. `delete` musí být idempotentní a vracet `true`, jen když objekt existoval.
4. `list` musí respektovat `limit` a vracet `nextPageToken`.

### `ObjectKeyGenerator.kt` (25 ř.)

`fun interface` + `ObjectKeyRequest(fileName, folder, contentType?)`.

Pojmenování je **storage-agnostická politika**, proto sídlí tady a ne v
backendu — každý backend dostane stejné rozvržení a konzument může politiku
vyměnit vlastním beanem. V `1.0.0` byla tato logika privátní metodou uvnitř
`S3FileStorageService`.

### `FileValidator.kt` (30 ř.)

`fun interface` + `FileCandidate(fileName, contentType, size, head)`.

`size` je skutečný počet bajtů, `head` jsou úvodní bajty pro kontrolu magic
bytes. Aplikuje se **nepodmíněně** při každém `store()`.

---

## 8. `validation/` — politika obsahu

### `FileNames.kt` (33 ř.)

`object` se dvěma funkcemi:

- `sanitize(fileName)` — odřízne cesty (`/` i `\`), whitespace na `_`, vyhodí
  vše kromě `[A-Za-z0-9._-]`, odstraní vedoucí tečky. Když nezbyde nic
  použitelného → `InvalidFileNameException`.
- `extensionOf(fileName)` — přípona malými písmeny bez tečky, nebo `null`.

### `MagicBytes.kt` (78 ř.)

Tabulka podpisů pro 16 typů: `image/jpeg`, `png`, `webp`, `gif`, `tiff`, `bmp`,
`application/pdf`, `zip`, `gzip`, OLE2 obal a šest Office typů (OOXML i legacy).

**Na pořadí v `SIGNATURES` záleží.** `detect()` vrací **první** shodu, takže
`application/zip` musí být zaregistrovaný **před** OOXML typy — jinak by se
obyčejný `.zip` detekoval jako `.docx`. Konkrétní Office typ pak z obalu určí
přípona v `ContentTypeDetector`. Totéž platí pro `OLE2` před legacy typy.

Proč jsou Office typy v tabulce vůbec, když jejich podpis je jen podpis ZIPu:
dokud tam nebyly, `isKnown()` pro ně vracelo `false`, ověřování se přeskočilo
a **spustitelný soubor deklarovaný jako `.docx` prošel bez jediné kontroly**.
Teď se alespoň potvrdí, že to ZIP container je.

Klíčový detail modelu: `Signature` drží **seznam částí (`Part`), které musí
platit VŠECHNY** na svých offsetech.

```kotlin
"image/webp" to listOf(
    // "RIFF" <4 bajty délky> "WEBP" — obě části jsou povinné
    Signature(part("RIFF"), part(8, "WEBP")),
),
```

Přesně tohle byla bezpečnostní chyba `1.0.0`: kontroloval se jen `RIFF`, takže
**WAV soubor prošel jako `image/webp`**. Model s jednou částí na podpis takový
test neumožňoval vyjádřit — proto ta struktura.

API: `isKnown(contentType)`, `matches(contentType, head)`, `detect(head)`.

### `ContentTypeDetector.kt` (44 ř.)

- `normalize(contentType)` — zahodí parametry (`; charset=…`), otrimuje,
  převede na malá písmena. Používá se **všude**, kde se typy porovnávají.
- `detect(head, fileName)` — **magic bytes vyhrávají nad příponou**, protože
  přípona je pod kontrolou útočníka. Fallback: mapa přípon, pak
  `application/octet-stream`.

**Jediná výjimka z pravidla „magic bytes vyhrávají": obalové formáty.**
`.docx`/`.xlsx`/`.pptx` **jsou** ZIP archivy a `.doc`/`.xls` **jsou** OLE2
compound files, takže magic bytes nikdy nemohou říct víc než „zip" nebo „ole2" —
není tu žádný konflikt, který by přípona mohla prohrát. `CONTAINER_REFINEMENTS`
proto dovolí příponě obal zpřesnit na konkrétní Office typ.

Bez toho každý Office upload bez deklarovaného content typu skončil jako
`application/zip` a jakýkoli rozumný whitelist ho odmítl. Výjimka je úzce
vymezená: zpřesnění nastane jen tehdy, když typ z přípony obal skutečně nese,
takže PDF přejmenované na `.docx` se pořád detekuje jako PDF (testy
`should not let refinement become a way past the magic bytes`).

### `DefaultFileValidator.kt` (70 ř.)

Vestavěná politika: limit velikosti, MIME whitelist, kontrola magic bytes.

Whitelist se normalizuje **jednou v konstruktoru** do `HashSet`. V `1.0.0` se
`properties.allowedMimeTypes.map { it.lowercase() }` alokoval nový seznam při
**každé** validaci.

Metody `validateSize` / `validateMimeType` / `validateMagicBytes` jsou veřejné
zvlášť, aby se daly testovat i použít jednotlivě.

### `UnknownTypePolicy.kt` (17 ř.)

`ALLOW` (default) / `REJECT` — co dělat s whitelistovaným typem, pro který
nemáme podpis, a nelze ho tedy ověřit proti obsahu. `1.0.0` takové typy tiše
přeskakoval; teď je to dokumentované a konfigurovatelné rozhodnutí.

---

## 9. `naming/` — generování klíčů

### `YearUuidKeyGenerator.kt` (43 ř.)

Jediné rozvržení klíče, které knihovna dodává:

```
documents/2026_1f7a8b2c-9d4e-4f31-b0a7-5c6e2f1a3d90.pdf
└───┬───┘ └┬─┘ └──────────────────┬──────────────────┘└┬─┘
  folder   rok            náhodné UUID               přípona
```

Dodané jméno souboru se do klíče **nedostane** — jen přípona, a to až poté, co
`FileNames.extensionOf` potvrdí, že to přípona vůbec může být. Klíč tedy nejde
ovlivnit tím, co uživatel nahraje, a dva uploady téhož souboru nikdy nekolidují.

`Clock` **i** `ZoneId` jsou parametry konstruktoru, takže generování je
deterministické a hranice roku testovatelná (`should take the year from the
configured zone, not the system default`). Jako konfigurační property zóna není
— rozhoduje jednu hodinu do roka a nestojí za řádek v referenční tabulce.

`folder` se normalizuje `trim('/')`, takže `/documents/` i `documents` dají
stejný prefix.

> Dřív tu byly tři strategie (`date-uuid`, `uuid`, `year-uuid`) a enum
> `NamingStrategy`. Zůstala jedna: víc rozvržení znamenalo konfigurační property,
> výčtový typ a `when` v generátoru za možnost, kterou nikdo nevyužil. Kdo chce
> jiné, implementuje `ObjectKeyGenerator` — ta cesta tu byla i předtím.

## 10. `internal/` — neveřejné vnitřnosti

### `ResolvedContent.kt` (169 ř.)

**Srdce invariantu I2.** Převádí `ContentSource` na obsah, u kterého známe
pravdivou velikost a umíme ho otevřít znovu.

```kotlin
internal interface ResolvedContent : Closeable {
    val size: Long           // skutečný počet bajtů
    val head: ByteArray      // prvních 64 bajtů (HEAD_BYTES)
    fun openStream(): InputStream
}
```

Tři privátní implementace a jedna vstupní funkce:

```kotlin
internal fun resolveContent(
    source: ContentSource, maxSize: Long, inMemoryThreshold: Long, tempDir: Path?,
): ResolvedContent
```

| Vstup | Chování |
|---|---|
| `Bytes` | `ByteArrayContent` — bez kopírování, kontrola limitu |
| `LocalFile` | `FileBackedContent(ownsFile = false)` — bez kopírování |
| `Stream` | `bufferStream()` — paměť po `inMemoryThreshold`, pak spill |

`bufferStream()` má jeden nenápadný trik:

```kotlin
// O jeden bajt za hranicí: přečtení TOHO bajtu je přesně to, co říká,
// že se obsah do paměti nevejde a musí se spillovat.
val cap = (min(inMemoryThreshold, maxSize) + 1)…
```

Dále: při spillu se v cyklu kontroluje `written <= maxSize`, takže se
nepřátelský upload nedočte do konce; při **jakémkoli** selhání se temp soubor
smaže; `FileBackedContent` s `ownsFile = true` maže svůj spill v `close()`.

> **Návratnost prostředků:** `resolveContent(...)` se **vždy** volá v `use { }`.
> Když to změníte, spill soubory zůstanou na disku.

**Vedlejší efekt, který stojí za zmínku:** tato vrstva zároveň zdarma vyřešila
streamy neznámé délky, které `1.0.0` neumělo vůbec.

---

## 11. `internal/s3/` — S3 backend

### `S3StorageBackend.kt` (347 ř.)

Největší soubor v repozitáři. `internal`, takže konzument ho nevidí — vynucení
abstrakce je Kotlinovské, ne jen konvenční.

```kotlin
internal class S3StorageBackend(
    s3: S3Client,
    presigner: S3Presigner,
    bucket: String,
    multipartThreshold: Long = MAX_SINGLE_PART_PUT,   // 5 GiB
    uploadPartSize: Long = UPLOAD_PART_SIZE,          // 512 MiB
) : StorageBackend, AutoCloseable
```

Poslední dva parametry jsou injektovatelné **právě proto, aby byla multipart
cesta testovatelná bez 5 GiB fixture** — testy ji projedou se 4bajtovými
částmi.

#### Konstanty a proč mají ty hodnoty

| Konstanta | Hodnota | Důvod |
|---|---|---|
| `FILE_NAME_METADATA` | `fileforge-filename` | S3 user metadata jde v HTTP hlavičkách → jméno se URL-enkóduje |
| `MAX_KEYS_PER_DELETE` | 1000 | tvrdý limit `DeleteObjects` |
| `MAX_SINGLE_PART_PUT` | 5 GiB | S3 odmítne jednorázový `PutObject` nad tím |
| `UPLOAD_PART_SIZE` | 512 MiB | bezpečně nad 5 MiB minimem; 512 MiB × 10 000 částí pokryje cokoli |

#### Centrální překlad chyb

```kotlin
private inline fun <T> call(action: String, notFoundKey: String? = null, block: () -> T): T
```

Každé volání SDK jde přes tuto funkci. Chytá `NoSuchKeyException`, pak
**`SdkException`** (ne `S3Exception`) — takže „connection refused“, selhání DNS
a timeouty socketu se přeloží taky. `1.0.0` je propouštěl jako surové AWS typy
přímo skrz abstrakci.

`mapped()` dělá ještě jedno rozlišení: `SdkClientException` (chyba bez HTTP
odpovědi) → `StorageUnavailableException`, protože to je „backend je
nedosažitelný“, je to retryovatelné a mapuje se na jiný HTTP status.

#### Netriviální operace

| Metoda | Co je na ní zvláštního |
|---|---|
| `put` | nad `multipartThreshold` přepne na `multipartPut` |
| `multipartPut` | `BoundedInputStream` na každou část; při selhání **abort**, jinak by osiřelé části dál stály za skladování |
| `delete` | S3 neřekne, zda objekt existoval → nejdřív `exists()`, pak `delete`. Dvě volání, dokumentovaná cena za `Boolean` |
| `deleteAll` | chunkuje po 1000; kontroluje `response.errors()` a vyhodí s prvním selháním |
| `list` | **jeden** `listObjectsV2`, ne paginátor: `.contents()` na paginátoru je eager |
| `presignGet` | `downloadAs` → `responseContentDisposition` |
| `close` | zavírá `s3` i `presigner` — backend je vlastní |

`contentDisposition()` skládá RFC 6266/5987 hlavičku: ASCII `filename=` pro
starší klienty **a** `filename*=UTF-8''…` s přesným jménem.

### `BoundedInputStream.kt` (38 ř.)

Pohled na následujících `limit` bajtů delegáta. `close()` **záměrně nedělá
nic** — podkladový stream je ještě potřeba pro další části multipart uploadu.
Kdyby zavíral, druhá část by selhala.

---

## 11a. `internal/filesystem/` — filesystem backend

Pro konzumenty na jednom stroji bez objektového úložiště (VPS, jednouzlový k3s,
PersistentVolume). Aktivuje se `fileforge.provider: filesystem`; AWS SDK se
v tom režimu vůbec nedotkne.

### Rozložení na disku

```
<root>/
├── <key>                               obsah, např. documents/2026_1f7a….pdf
├── .fileforge/tmp/                     rozpracované zápisy (nikdy nejsou objekty)
└── .fileforge/meta/<key>.properties    sidecar: contentType, checksum, meta.<jméno>
```

Sidecar je `java.util.Properties` v UTF-8. **Žádná JSON závislost** — knihovna
záměrně nemá žádnou.

### `FilesystemStorageBackend.kt` (560 ř.)

```kotlin
internal class FilesystemStorageBackend(
    root: Path,
    fsync: Boolean = true,
    directoryPermissions: Set<PosixFilePermission>? = null,
    filePermissions: Set<PosixFilePermission>? = null,
    tempMaxAge: Duration = 1h,
    clock: Clock = Clock.systemUTC(),
) : StorageBackend
```

Konstruktor si root převede na **reálnou cestu** (`toRealPath()`), vytvoří
`.fileforge/tmp` a `.fileforge/meta` a smaže temp soubory starší než
`tempMaxAge` — to je celý „úklid po pádu“; scheduler knihovna nemá a mít nebude.

| Metoda | Co je na ní zvláštního |
|---|---|
| `put` | stream → temp soubor v `.fileforge/tmp/` (stejný FS jako cíl, takže `move` je atomický), cestou SHA-256 a počítání bajtů; `force(true)`; smazání **starého** sidecaru; `ATOMIC_MOVE + REPLACE_EXISTING`; nový sidecar stejnou cestou (temp + move). Nesedí-li délka s `contentLength`, put selže. Selže-li zápis sidecaru, smaže se i obsah — put buď uloží objekt i s popisem, nebo nenechá pod klíčem nic. Vstupní stream zavírá vždy (I3). |
| `get` / `head` | zdrojem pravdy je **obsahový soubor**. Chybí-li sidecar (ruční kopie, pád mezi dvěma `move`), content type se odvodí z přípony (`ContentTypeDetector.forExtension`), `checksum = null`, metadata prázdná. Chybí-li obsah, je to `FileNotFoundStorageException`, i když sidecar existuje. `get` bere velikost z **otevřeného** kanálu, ne z atributů — přepis mezi tím nahradí soubor, ne ten, který čteme. |
| `exists` | regulární soubor (`NOFOLLOW_LINKS`); složka ani symlink nejsou objekt |
| `delete` / `deleteAll` | smaže obsah i sidecar a **prořeže prázdné složky** až pod root (resp. pod `meta/`), aby výpis s delimiterem nehlásil prázdné „složky“ — S3 je nemá |
| `list` | deleguje na `KeyListing` |
| `presignGet` | vždy `PresignNotSupportedException` — lokální soubor nemá URL |

**Klíč → cesta (I4 jako obrana do hloubky, I12, I13).** `validateKey()` odmítne
prázdný klíč, absolutní klíč, `\`, NUL, prázdný segment (`a//b`, `a/`), segmenty
`.` a `..` a první segment `.fileforge`. Pak `resolve().normalize()` musí zůstat
pod rootem. U čtení se navíc reálná cesta rodiče porovná s reálným rootem;
`createDirectories()` je ručně psané právě proto, aby symlink po cestě
**odmítlo**, místo aby ho následovalo, a aby oprávnění nastavilo explicitně
(umask by je jinak ořízl).

**Chyby.** Vše jde přes `storage(action, key) { … }`: `IOException` →
`StorageUnavailableException`, nevalidní klíč a kolize → `FileStorageException`,
chybějící objekt → `FileNotFoundStorageException`. **Zpráva jmenuje klíč, nikdy
cestu** — absolutní root je interní detail; cesta je jen v `cause`. Selhání
*vstupního* streamu (klient zmizel) je `FileStorageException`, ne
„úložiště nedostupné“.

**Souběh.** `delete` může prořezat složku, do které jiný `put` právě míří.
`moveIntoPlace()` proto při `NoSuchFileException` znovu vytvoří složky
a zkusí to až třikrát.

### `KeyListing.kt` (192 ř.)

S3 sémantika výpisu nad stromem složek, líně (I7):

- **Pořadí** podle UTF-8 bajtů celého klíče. Naivní seřazený průchod je špatně:
  `a-b` < `a/b` jako klíč, ale průchod navštíví složku `a` dřív. Položky každé
  složky se proto řadí podle `name` u souborů a `name + "/"` u složek.
  `compareKeys()` porovnává **code pointy** (= pořadí UTF-8 bajtů); prosté
  `String.compareTo` porovnává UTF-16 jednotky a znaky mimo BMP řadí špatně.
- **Prefix je řetězcový**, ne složka (`documents/2026_1`). Složky, které nemohou
  obsahovat ani vést ke shodě, se neotevřou.
- **Delimiter**: klíče se sbalí do `commonPrefixes`, každý jednou; klíče
  a prefixy dohromady se počítají do `limit`. Složka, jejíž klíče se všechny
  sbalí do stejného prefixu, se neprochází — stačí ověřit, že obsahuje aspoň
  jeden soubor (S3 nemá prázdné složky).
- **Page token** je poslední vrácená položka (klíč nebo prefix); další stránka
  pokračuje striktně za ním, takže sbalený prefix se nezopakuje. Složky celé
  před tokenem se přeskočí bez otevření.
- Symlinky a cokoli, co není soubor nebo složka, se přeskočí; `.fileforge/` v rootu taky.

---

## 12. `exception/` — hierarchie chyb

### `FileForgeExceptions.kt` (127 ř.)

Základ `FileStorageException(message, cause)` a 8 podtypů.

Design pravidlo: **podtypy vystavují fakta jako properties**, ne v textu
zprávy. V `1.0.0` bylo `actualSize`/`maxSize` zahrabané ve stringu, takže si
volající nemohl postavit rozumnou chybovou odpověď bez parsování textu.

| Typ | Properties |
|---|---|
| `FileNotFoundStorageException` | `key` |
| `FileSizeExceededException` | `actualSize: Long?`, `maxSize: Long` |
| `UnsupportedFileTypeException` | `contentType`, `allowedTypes: Set<String>` |
| `ContentMismatchException` | `declaredContentType`, `detectedContentType?` |
| `StorageUnavailableException` | — (S3 nedosažitelné, I/O chyba disku, plný disk; zpráva bez hostů a cest) |
| `PresignNotSupportedException` | `provider` — backend neumí URL (filesystem); trvalé, ne přechodné |
| `UnknownStorageProfileException` | `profile`, `knownProfiles` |

`actualSize` je **nullable** úmyslně: když se upload přeruší v okamžiku
překročení limitu, skutečnou velikost neznáme a předstírat ji by bylo lhaní.
Zpráva se podle toho mění.

---

## 13. `autoconfigure/` — Spring wiring

Jediný balíček se závislostí na Spring Boot autoconfigure (a ta je
`compileOnly`).

### Čtyři auto-konfigurace a jejich pořadí

`META-INF/spring/…AutoConfiguration.imports` má **čtyři** položky v tomto pořadí:

```
net.mimochodek.fileforge.autoconfigure.S3StorageAutoConfiguration
net.mimochodek.fileforge.autoconfigure.FilesystemStorageAutoConfiguration
net.mimochodek.fileforge.autoconfigure.FileForgeAutoConfiguration
net.mimochodek.fileforge.autoconfigure.FileForgeWebAutoConfiguration
```

### `S3StorageAutoConfiguration.kt` (98 ř.)

```kotlin
@AutoConfiguration
@ConditionalOnClass(S3Client::class)
@ConditionalOnProperty(prefix = "fileforge", name = ["provider"],
                       havingValue = "s3", matchIfMissing = true)
public class S3StorageAutoConfiguration {

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingBean(StorageBackend::class)
    @EnableConfigurationProperties(S3Properties::class)
    public class S3BackendConfiguration { … }
}
```

**Vnořená konfigurace není kosmetika.** `@EnableConfigurationProperties` váže
a validuje properties *eagerně*. Kdyby byla na vnější třídě, konzument, který
publikuje vlastní `StorageBackend`, by byl přesto nucen nakonfigurovat
`fileforge.s3.bucket`, který nikdy nepoužije. Tohle odhalil až
`ApplicationContextRunner` test.

`S3Client` a `S3Presigner` se **nepublikují jako beany** (I6). Vznikají uvnitř,
vlastní je backend a zavírají se s ním (`@Bean(destroyMethod = "close")`).

Detail, na který se dá naletět podruhé: path-style access se nastavuje
**přesně na jednom místě**. V `1.0.0` byl nastavený zároveň na builderu
(`forcePathStyle`) i na `S3Configuration` a AWS SDK takový klient odmítne
zkonstruovat — bean `s3Client` tak nešel vytvořit **nikdy** a od `1.0.0` si to
nikdo nevšiml, protože neexistoval autoconfig test.

### `FilesystemStorageAutoConfiguration.kt` (49 ř.)

Postavená **stejně** jako S3 varianta, se stejnými API (existují v Boot 3.5
i 4.x):

```kotlin
@AutoConfiguration
@ConditionalOnProperty(prefix = "fileforge", name = ["provider"], havingValue = "filesystem")
public class FilesystemStorageAutoConfiguration {

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingBean(StorageBackend::class)
    @EnableConfigurationProperties(FilesystemProperties::class)
    public class FilesystemBackendConfiguration { … }
}
```

Žádný `@ConditionalOnClass` — nepotřebuje nic mimo JDK. **Nesahá na žádný typ
AWS SDK**; test `…should start without the AWS SDK on the classpath` to ověřuje
s odfiltrovaným `software.amazon.awssdk`. S `provider: filesystem` zůstává
S3 auto-konfigurace neaktivní a `fileforge.s3.*` se vůbec neváže.

### `FilesystemProperties.kt` (98 ř.)

Prefix `fileforge.filesystem`: `root: Path?` (povinný), `createRoot = false`,
`fsync = true`, `directoryPermissions = "rwxr-x---"`,
`filePermissions = "rw-r-----"`, `tempMaxAge = 1h`.

Fail-fast (I10) ve dvou vrstvách: `init` hlídá chybějící root, nevalidní
řetězec oprávnění a nekladný `temp-max-age`; `prepareRoot()` (volá ho až bean
backendu, protože má vedlejší efekt) hlídá neexistující root bez `create-root`,
root, který není složka, a root bez práva zápisu. Každá zpráva jmenuje property.
`create-root` je defaultně **vypnuté** — překlep nebo nepřimountovaný volume musí
shodit start, ne tiše plnit filesystém kontejneru.

### `FileForgeAutoConfiguration.kt` (87 ř.)

```kotlin
@AutoConfiguration(after = [S3StorageAutoConfiguration::class, FilesystemStorageAutoConfiguration::class])
@EnableConfigurationProperties(FileForgeProperties::class)
```

Backend-agnostické wiring. Tři beany, každý s `@ConditionalOnMissingBean`:

| Bean | Typ | Poznámka |
|---|---|---|
| `fileForgeObjectKeyGenerator` | `ObjectKeyGenerator` | `Clock.system(zone)` z konfigurace |
| `fileForgeValidator` | `FileValidator` | z `fileforge.validation` |
| `fileStorage` | `FileStorage` | navíc `@ConditionalOnBean(StorageBackend::class)` |

`after = [...]` je nutné, aby `@ConditionalOnBean(StorageBackend)` backend
vůbec viděl.

Privátní `toStorageProfiles()` převádí properties na `Map<String, StorageProfile>`
a obsahuje pravidlo: **profil, který nepřepisuje nic, si nechá injektovaný
validátor** (tedy i konzumentův vlastní) a přispěje jen folderem.

### `FileForgeProperties.kt` (164 ř.)

Osm tříd v jednom souboru, prefix `fileforge`:

```
FileForgeProperties         provider, naming, validation, buffering, web, profiles
├── NamingProperties        strategy, keepExtension, zone
├── ValidationProperties    maxFileSize, allowedMimeTypes, verifyMagicBytes, unknownTypePolicy
├── BufferingProperties     inMemoryThreshold, tempDir
├── WebProperties           problemDetails
│   └── ProblemDetailsProperties   enabled
└── ProfileProperties       folder, validation
    └── ProfileValidationProperties   (vše nullable) + isEmpty() + mergedWith()
```

Validace a pojmenování **nejsou** pod prefixem providera. Je to
storage-agnostická politika — filesystem backend díky tomu nečte nic
z `fileforge.s3.*`. `provider` má konstanty `PROVIDER_S3` a `PROVIDER_FILESYSTEM`.

`ProfileValidationProperties` má **všechna pole nullable** a to je podstatné.
Nevnořená, nenullable `ValidationProperties` by způsobila past: nastavit
v profilu jen `max-file-size` by tiše resetovalo ostatní pole na **defaulty
knihovny**, ne na nakonfigurované globální hodnoty. `mergedWith(global)` skládá
přepisy pole po poli.

Velikosti jsou Spring `DataSize` (`50MB`, `512KB`, i prostý počet bajtů).

### `S3Properties.kt` (45 ř.)

Prefix `fileforge.s3`. Jen skutečně S3-specifické věci. Povinný je **pouze**
`bucket`.

| Property | Změna proti `1.0.0` |
|---|---|
| `endpoint: URI?` | **volitelný** — býval aktivační spouštěč, takže pro AWS se musel vymýšlet falešný endpoint |
| `accessKey` / `secretKey` | **volitelné** — bez nich se použije AWS default credential chain (IAM role, instance profily, SSO) |
| `pathStyleAccess` | **konfigurovatelný** — býval zadrátovaný na `true` |

`init` blok vynucuje tři pravidla s čitelnými zprávami (I10):
neprázdný bucket, neprázdný region, a klíče nastavené **oba, nebo ani jeden**.

> **Proč `init { require(...) }` a ne `@Validated` / JSR-380:** JSR-380
> potřebuje hibernate-validator na runtime classpath konzumenta, a **bez něj se
> `@Validated` tiše ignoruje** — chybějící bucket by pak stejně skončil surovým
> `BindException`. `init` funguje vždy a nevnucuje konzumentovi závislost.

### `FileForgeWebAutoConfiguration.kt` (28 ř.)

```kotlin
@ConditionalOnClass(ProblemDetail::class)
@ConditionalOnWebApplication
@ConditionalOnProperty(prefix = "fileforge.web.problem-details",
                       name = ["enabled"], havingValue = "true")
```

Tři podmínky, defaultně **vypnuto**. Knihovna nesmí konzumentovi převzít
zpracování chyb bez vyžádání.

---

## 14. `web/` — volitelná Spring MVC integrace

`spring-web` je `compileOnly`. Důsledky, které je potřeba udržet:

- na runtime classpath konzumenta se nic nepřidá,
- knihovna zůstane použitelná i mimo webovou aplikaci,
- v testech je `spring-web`, `spring-webmvc` a `jakarta.servlet-api` jen
  `testImplementation`.

### `MultipartFileExtensions.kt` (44 ř.)

Jedna extension funkce:

```kotlin
@JvmOverloads
public fun FileStorage.store(
    file: MultipartFile, folder: String = "",
    profile: String? = null, metadata: Map<String, String> = emptyMap(),
): StoredFile
```

Tohle je adaptér, který si psala každá konzumující aplikace sama. Pět řádků
ceremoniálu z README `1.0.0` je teď jeden řádek.

Dva detaily uvnitř: `file.contentType` se předá jako **deklarovaný** typ (tedy
se ověří proti magic bytes, ne uvěří), a `file.size` jde do
`ContentSource.Stream` jen jako nápověda.

### `FileForgeProblemDetailsHandler.kt` (99 ř.)

`@RestControllerAdvice` mapující hierarchii na RFC 7807. Fakta z exceptions se
připojují jako problem extensions (`maxSize`, `allowedTypes`, `key`, …).

| Exception | Status |
|---|---|
| `FileNotFoundStorageException` | 404 |
| `FileSizeExceededException` | 413 |
| `UnsupportedFileTypeException` | 415 |
| `ContentMismatchException` | 415 |
| `InvalidFileNameException` | 400 |
| `StorageUnavailableException` | 503 |
| `PresignNotSupportedException` | 501 (s `provider`) |
| `FileStorageException` (ostatní) | 500 |

Poslední dvě větve **logují příčinu a reportují genericky** — jejich zprávy
obsahují jména bucketů a interních hostů, která nemají co dělat u klienta.
Test `…without leaking internals` to hlídá.

---

## 15. `resources/` — kontrakt starteru

### `spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` (4 ř.)

Seznam auto-konfigurací. **Nejkřehčí soubor v repozitáři** — přejmenování
třídy bez úpravy tohoto souboru knihovnu tiše vypne u všech konzumentů.
Proto `…should register every auto-configuration in the imports file` čte tento
resource z classpath a porovnává s `::class.java.name`.

### `spring-configuration-metadata.json` (250 ř.)

Metadata pro IDE completion: 8 groups, 22 properties, 2 hints.

**Udržuje se ručně** — a to je rozhodnutí podložené důkazy, ne lenost:

1. `1.0.0` deklarovalo `annotationProcessor(spring-boot-configuration-processor)`,
   což Kotlin **nikdy nespustí**.
2. kapt vyzkoušen: procesor se spustí, ale pro konstruktorově vázané Kotlin
   třídy vyprodukuje **group entries a nula properties**.
3. Podporovaný `additional-spring-configuration-metadata.json` se **nesloučí**,
   protože kapt nedává resources na classpath procesoru.

Ponechat plugin, který nedodá to, co slibuje, by zopakovalo chybu `1.0.0`.
Místo toho ruční JSON + `ConfigurationMetadataTest`, který očekávané klíče
**derivuje reflexí z properties tříd** a vyžaduje přesnou shodu.

> **Přidáváte property? Musíte upravit i tento JSON**, jinak build padne. To je
> účel.

---

## 16. Testy — co která třída chrání

314 testů, 0 skipped. Integrační testy vyžadují Docker.

| Soubor | Ř. | Co chrání |
|---|---|---|
| `DefaultFileStorageTest` | 404 | Pipeline. Nested klasy `Storing`, `ValidationIsUnconditional`, `SizeIsMeasuredNotTrusted`, `Reading`, `Managing`, `PresignedUrls` — mapují se přímo na invarianty I1–I4. |
| `internal/s3/S3StorageBackendTest` | 551 | Tvar requestů, překlad chyb, batching, stránkování, multipart upload i abort, Content-Disposition (včetně neASCII). MockK. |
| `spi/StorageBackendContractTest` | 339 | **Kontrakt SPI**, abstraktní: round-trip, přepis, metadata, not-found, idempotentní mazání, `deleteAll`, žádné prázdné složky, pořadí výpisu (`a-b` < `a/b`), prefix jako řetězec, stránkování, delimiter + stránkování, uvolnění streamu. Spouští ho tři podtřídy: `InMemoryStorageBackendContractTest`, `FilesystemStorageBackendContractTest` (`@TempDir`) a `S3StorageBackendContractTest` (versitygw). Nový backend = nová podtřída o 5 řádcích. |
| `internal/filesystem/FilesystemStorageBackendTest` | 604 | Co musí umět jen filesystem: rozložení a SHA-256, tabulka nepovolených klíčů přes **všechny** operace (zpráva jmenuje klíč, neprozradí root), symlinky ven z rootu, `.fileforge/` mimo výpis, selhávající stream nenechá nic, chybějící/poškozený sidecar, úklid temp při startu, POSIX oprávnění, 50 MB generovaný stream, UTF-8 vs UTF-16 pořadí. |
| `autoconfigure/FilesystemStorageAutoConfigurationTest` | 218 | Aktivace přes `provider`, binding a defaulty, fail-fast zprávy, žádné S3 beany ani properties, start **bez AWS SDK na classpath**, back-off. |
| `FilesystemPipelineTest` | 146 | Konzument jen s YAML ze zadání: PDF/JPEG/PNG/DOC/DOCX přes `MultipartFile` a profil, čtení, výpis, mazání, podvržený soubor odmítnut a **nic nezapsáno**, `downloadUrl` → 501 typ. |
| `FileForgeIntegrationTest` | 156 | Pipeline proti **skutečnému** S3 endpointu (versitygw) a to, co umí jen S3: presigned GET s `Content-Disposition`, **reálný multipart s 5 MiB částmi**. Chování SPI je v contract suite. |
| `testsupport/VersityGateway` | 89 | Jeden sdílený versitygw kontejner pro všechny S3 testy, startuje líně při prvním použití. |
| `autoconfigure/FileForgeAutoConfigurationTest` | 276 | Kontrakt starteru: aktivace, binding, defaulty, fail-fast, back-off, imports soubor. **Nejcennější test v repozitáři** — jeho absence v `1.0.0` skryla nekonstruovatelný bean. |
| `autoconfigure/ConfigurationMetadataTest` | 259 | Drift metadat (I9). Obsahuje vlastní mini JSON parser, aby knihovna nemusela mít JSON závislost ani v testech. |
| `StorageProfileTest` | 206 | Profily na úrovni pipeline: folder, přepis validátoru, limit při čtení, neznámý profil. |
| `autoconfigure/ProfilePropertiesTest` | 150 | Profily end-to-end: z konfigurace až po vynucení, včetně dědění nenastavených polí. |
| `validation/DefaultFileValidatorTest` | 150 | Limit, whitelist, magic bytes — včetně regresního testu „WAV nesmí projít jako webp“. |
| `testsupport/InMemoryStorageBackend` | 126 | **Není to mock, je to úplný backend** a prochází stejnou contract suite (od 3.0.0 včetně stránkování s delimiterem). Existuje, aby držel SPI u slibu: kdyby kdy potřeboval vlastní validaci nebo pojmenování, je šev na špatném místě. |
| `ReadmeSetupTest` | 285 | **Drží README u pravdy** — S3 recept i filesystem recept (nested `FilesystemRecipe`). Nabootuje přesně tu konfiguraci, kterou README nabízí jako hotový recept, a uloží přesně tu směsici souborů, kterou slibuje zvládnout. Copy-paste blok, který nikdo nespouští, se od kódu odchýlí v tichu. |
| `OfficeUploadTest` | 91 | Celá cesta pro PDF, fotky a Office soubory přes `MultipartFile`, s deklarovaným content typem i bez něj. |
| `web/MultipartFileExtensionsTest` | 95 | Že extension je bezpečná konstrukcí (deklarovaný typ se ověřuje, `size` se neuvěří). |
| `autoconfigure/WithoutSpringWebTest` | 84 | Pustí celou knihovnu s **úplně skrytým artefaktem `spring-web`**. Drží u pravdy tvrzení, že MVC integrace nic nestojí — jeden neopatrný import v autokonfiguraci a každý ne-webový konzument dostane `NoClassDefFoundError` při startu. Součástí je guard, který ověřuje, že filtr opravdu filtruje. |
| `web/FileForgeProblemDetailsHandlerTest` | 101 | Mapování statusů, problem extensions, neunikání interních detailů. |
| `naming/DefaultObjectKeyGeneratorTest` | 88 | Tři strategie, unikátnost, a že se datum bere z **konfigurované** zóny. |
| `autoconfigure/FileForgeWebAutoConfigurationTest` | 62 | Že je advice defaultně vypnutý a neaktivuje se mimo web. |
| `validation/FileNamesTest` | 55 | Path traversal, Windows cesty, degenerovaná jména. |
| `validation/ContentTypeDetectorTest` | 36 | Že magic bytes vyhrávají nad lživou příponou. |
| `testsupport/Fixtures` | 12 | Bajtové fixtures se **skutečně správnými** magic bytes, plus `WAV` jako negativní případ. |

### Testovací infrastruktura — dvě věci, na které pozor

**Docker API.** `build.gradle.kts` pinuje `systemProperty("api.version", "1.43")`.
docker-java si defaultně vyjednává v1.32, což Docker Engine 29+ odmítá
(minimum v1.40) — Testcontainers pak reportuje „no Docker“ a **celá integrační
sada se tiše přeskočí**. Přebít lze `-PdockerApiVersion=1.47`.

**Gradle v Dockeru na Windows.** Při `core.autocrlf=true` má `gradlew`
v pracovní kopii CRLF a Linux ho v kontejneru nespustí (`/bin/sh^M`). Wrapper
jde spustit přímo, bez úpravy souboru:

```bash
MSYS_NO_PATHCONV=1 docker run --rm -v "$(pwd -W):/w" -w /w \
  -v fileforge-gradle-home:/root/.gradle -v /var/run/docker.sock:/var/run/docker.sock \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal eclipse-temurin:21-jdk \
  java -cp gradle/wrapper/gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain build
```

Kontejner běží jako **root**, který obchází oprávnění souborů — testy proto
nesimulují „root není zapisovatelný“ přes `chmod`; I/O selhání se vyvolává
jinak (temp složka nahrazená souborem).

**Image je pinnutý** na `versity/versitygw:v1.8.0` a readiness se testuje
**HTTP sondou**, ne otevřeným portem — otevřený port neznamená, že S3 API už
obsluhuje.

**Každý integrační test je samostatný** ve vlastním folderu s UUID. Žádné
`@Order`, žádný sdílený `lateinit` stav — selhání jednoho testu nekaskáduje do
zbytku a každý se dá spustit izolovaně.

---

## 17. Build — `build.gradle.kts` po částech

| Sekce | Co je důležité |
|---|---|
| `plugins` | `kotlin.jvm`, `kotlin.plugin.spring`, `dokka 2.0.0`, `nmcp.aggregation`, `java-library`, `maven-publish`, `signing`. **Žádný kapt** — viz sekce 15. |
| `dependencies` | AWS SDK je **`implementation`**, ne `api` → v POM skončí jako `runtime` a nestojí konzumentovi na compile classpath. `slf4j-api` deklarovaná. `spring-boot-autoconfigure` a `spring-web` `compileOnly`. Z `awssdk:s3` je vyloučen `netty-nio-client`: knihovna staví jen synchronní `S3Client`, takže async Netty stack byl 4 MB kódu, který se nikdy nespustí. Výsledek: 37 artefaktů / 10,7 MB místo 48 / 14,7 MB. |
| `kotlin { explicitApi() }` | Vynucuje explicitní viditelnost a návratové typy na celé veřejné ploše. Ověřeno: odebrání `public` build shodí. |
| `kotlin { languageVersion/apiVersion = 2.1, coreLibrariesVersion = "2.1.10" }` | Kompilátor je 2.3, ale metadata se zapisují ve verzi 2.1 a stdlib v POM zůstává 2.1.10. Kompilátor čte metadata nejvýš o jednu verzi novější než on sám → bez tohoto by 2.1.0 rozbilo konzumenty na Kotlinu 2.0/2.1. |
| `java` | JVM toolchain 21, `withSourcesJar()`, `withJavadocJar()`. |
| `tasks.named<Jar>("javadocJar")` | `from(tasks.named("dokkaJavadoc"))`. Bez tohoto `withJavadocJar()` zabalí výstup tasku `javadoc`, který tady nemá Java sources → `1.0.0` publikovalo **prázdný javadoc jar**, přestože Dokku aplikovalo. |
| `tasks.test` | JUnit Platform + pin Docker API verze. |
| `publishing` | `artifactId = "fileforge"` + POM metadata (licence, developers, scm). |
| `signing` | In-memory PGP klíče z Gradle properties; podpis je povinný, jen když je klíč k dispozici (lokální build tak nevyžaduje GPG). |
| `nmcpAggregation` | Maven Central Portal, `publishingType = "AUTOMATIC"`. |

### Publikace

`.github/workflows/publish.yml` se spouští na **`release: published`**, ne na
push tagu. Verze artefaktu pochází z `build.gradle.kts`, ne z tagu — musí se
držet v synchronizaci. Každá verze se dá publikovat jen jednou.

---

## 18. Časté úkoly

### Archivovat místo mazání

Častý požadavek: fotky se nemají mazat, ale „odložit do archivu". Knihovna na to
**nemá žádnou operaci a mít ji nebude** — archivace patří do vaší relační
databáze.

```kotlin
@Entity
class Photo(
    val storageKey: String,
    var archivedAt: Instant? = null,   // null = aktivní
)

fun archive(photo: Photo) { photo.archivedAt = Instant.now() }   // to je celé
fun restore(photo: Photo) { photo.archivedAt = null }
```

Proč ne přesun objektu v úložišti:

- **Nic se nekopíruje.** „Přesun" na S3 je plná serverová kopie celého objektu
  a následné mazání — u 10 000 fotek 20 000 operací za nic.
- **Je to atomické.** Jedna změna v transakci. Copy + delete jsou dvě volání
  a mezi nimi existuje okamžik, kdy platí jen polovina.
- **Klíč se nemění**, takže nemůže vzniknout rozpor mezi databází a bucketem.
  Přesun naopak vyžaduje uložit nový klíč — a když se to nepovede, ukazuje
  databáze na neexistující objekt.
- **Vrácení z archivu je okamžité.**

Jediný případ, kdy by fyzický přesun dával smysl, je když na prefixu `archive/`
něco skutečně jedná — typicky S3 lifecycle pravidlo („po 30 dnech do
Glacieru"). Pak si kopii a mazání naprogramujte v aplikaci nad `StorageBackend`,
nebo si rozšiřte vlastní backend; do obecného API knihovny to nepatří, protože
je to neatomická operace, kterou drtivá většina konzumentů nepotřebuje.

> Poznámka k historii: `1.0.0` mělo `archive(sourceKey, targetKey)`, jehož
> vlastní KDoc přiznával „Archive = generic move". `2.0.0` to přejmenovalo na
> `move()`. Zrušeno úplně, protože zdrojem pravdy o tom, co je archivované, je
> databáze aplikace, ne rozložení klíčů v bucketu.

### Přidat nový storage backend

1. Implementujte `StorageBackend` (8 metod). Vzory: `InMemoryStorageBackend`
   (nejkratší) a `FilesystemStorageBackend` (úplný, s překladem chyb).
2. Přeložte chyby do `exception/`. Nic vlastního nesmí uniknout; zprávy bez
   interních cest a hostů.
3. Přidejte podtřídu `StorageBackendContractTest` — pět řádků — a nechte ji
   projít. Tam je celá S3 sémantika výpisu, kterou je snadné rozbít.
4. Novou auto-konfiguraci aktivujte přes `@ConditionalOnProperty(… havingValue = "<jméno>")`
   a properties svažte ve **vnořené** `@Configuration` s
   `@ConditionalOnMissingBean(StorageBackend::class)`.
5. Zapište třídu do `AutoConfiguration.imports` **před** `FileForgeAutoConfiguration`
   a přidejte ji do `after = [...]` u `FileForgeAutoConfiguration`.
6. Rozšiřte `ConfigurationMetadataTest`-krytá metadata o nové properties
   (a `expectedProperties()` / `expectedGroups()` v testu).

Kód konzumenta se nemění ani o znak. To je celý smysl toho švu.

### Přidat podporovaný MIME typ

1. Podpis do `MagicBytes.SIGNATURES`. **Potřebuje-li typ víc než jednu
   kontrolu, uveďte všechny části** — přesně tady vznikla webp/WAV chyba.
2. Příponu do `ContentTypeDetector.BY_EXTENSION`.
3. Test do `DefaultFileValidatorTest` — pozitivní **i negativní** případ
   (podobný formát, který projít nesmí).
4. Fixture do `Fixtures`, má-li smysl.

### Přidat konfigurační property

1. Parametr do příslušné `*Properties` třídy (s defaultem).
2. **Záznam do `spring-configuration-metadata.json`** s `description`
   a `sourceType` — bez toho `ConfigurationMetadataTest` padne.
3. Binding test do `FileForgeAutoConfigurationTest`.
4. Řádek do referenční tabulky v `README.md`.

### Přidat metodu do veřejného API

1. `FileStorage` (s defaulty, chcete-li ergonomii).
2. `DefaultFileStorage` (kompilátor vynutí).
3. Potřebuje-li novou operaci backendu → `StorageBackend` (**bez defaultů**),
   `S3StorageBackend` **a** `InMemoryStorageBackend`.
4. Testy na obou úrovních + integrační, jde-li o chování S3.
5. `README.md`; při breaking změně i `MIGRATION-*.md`.

### Vydat verzi

1. `version` v `build.gradle.kts`.
2. Merge do `master`.
3. Publikovat GitHub Release na odpovídajícím `vX.Y.Z` tagu.

---

## 19. Pasti a známé nedodělky

### Pasti

**Path-style access nastavujte na jednom místě.** Builder `forcePathStyle`
**nebo** `S3Configuration.pathStyleAccessEnabled`, ne obojí — AWS SDK takový
klient odmítne zkonstruovat. Tohle už jednou nefungovalo celou verzi.

**`resolveContent()` vždy v `use { }`.** Jinak zůstávají spill soubory na disku.

**`BoundedInputStream.close()` musí zůstat no-op.** Multipart upload potřebuje
podkladový stream pro další části.

**Přejmenování auto-konfigurace znamená úpravu `AutoConfiguration.imports`.**
Bez toho se knihovna u konzumentů tiše vypne.

**Defaulty v SPI nepřidávat** (I8). V `FileStorage` naopak ano.

**Nové podpisy do `MagicBytes.SIGNATURES` patří za obalový typ**, ne před něj —
`detect()` vrací první shodu. Přidáte-li OOXML typ před `application/zip`,
obyčejný ZIP se začne detekovat jako Word.

**Spring Boot má vlastní limit uploadu, a platí dřív než náš.**
`spring.servlet.multipart.max-file-size` je defaultně **1 MB**. Nastavení
`fileforge.validation.max-file-size` na 20 MB samo nic nezmění — request
skončí na Springu, ještě než ho knihovna uvidí. README to má mezi
„Common mistakes" jako první bod.

**`fileforge.provider` má default `s3`.** Přidání závislosti bez konfigurace
tedy **shodí start** s `fileforge.s3.bucket must be configured`. Je to
zamýšleno (fail-fast), je to dokumentované v README i migračním průvodci,
a vypíná se nastavením `fileforge.provider` na cokoli jiného.

**Filesystem: klíč nemůže být zároveň složkou.** `a` a `a/b` nemohou existovat
současně (`a` by musel být soubor i složka). S3 to umí; generované klíče to
nikdy nedělají, takže to contract suite netestuje a filesystem backend to
odmítne `FileStorageException`. Píšete-li testy s ručními klíči, vyhněte se tomu.

**Filesystem: pořadí výpisu není pořadí průchodu.** Kdo bude měnit
`KeyListing`, ať nejdřív pustí contract test `…byte order of the keys…` —
`sortName` s lomítkem u složek a `compareKeys` přes code pointy jsou tam
z konkrétních důvodů (sekce 11a).

**Filesystem: zprávy výjimek bez cest.** `IOException` z NIO nese absolutní
cestu ve zprávě. Proto se vždy balí jako `cause`, nikdy se jeho zpráva
nekopíruje do naší.

**Profilová validace se dědí pole po poli.** Nepřevádějte
`ProfileValidationProperties` na nenullable typ — tiše by to resetovalo
nepřepsaná pole na defaulty knihovny místo na globální konfiguraci.

### Známé nedodělky

- **`delete()` u S3 stojí dvě volání** (`exists` + `delete`), protože S3
  neřekne, zda objekt existoval. Dokumentovaná cena za návratový `Boolean`.
  Kdyby to někdy tlačilo, nabízí se varianta `deleteQuietly()` bez návratové
  hodnoty.
- **Filesystem: žádné range čtení** (`get(key, range)`) — možné budoucí
  rozšíření SPI, zatím nepotřebné.
- **Filesystem: Boot 4.x není v testovacím běhu.** Auto-konfigurace používá jen
  API společná pro Boot 3.5 a 4.x, ale testy běží proti Boot 3.5.6.
- **Dokka je stále na V1 pluginu** (build hlásí deprecation warning). Migrace
  na V2 je neurgentní úklid.

---

## 20. Slovníček pojmů

Abecedně. Pojmy, které se v kódu a v této dokumentaci opakují.

**API (Application Programming Interface)** — rozhraní, které **voláte**.
Knihovna ho implementuje, vy jste klient. V FileForge je to `FileStorage`.

**Atomická operace** — buď se provede celá, nebo vůbec. `move()` atomický
**není**: skládá se z kopie a mazání, takže mezi nimi existuje okamžik, kdy
platí jen polovina.

**Auto-konfigurace** — třída, kterou Spring Boot najde a spustí sám, bez toho
aby ji kdokoli importoval. Registruje se souborem
`META-INF/spring/…AutoConfiguration.imports`. Díky ní stačí přidat závislost
a knihovna se „sama zapojí“.

**Backend** — konkrétní úložiště, kam soubory fyzicky padají. FileForge dodává
S3 backend; přidat filesystem nebo Azure znamená implementovat `StorageBackend`.

**Back-off** (v kontextu Springu) — „ustoupení“. Když konzument nadeklaruje
vlastní bean stejného typu, knihovna svůj nevyrobí. Zajišťuje to anotace
`@ConditionalOnMissingBean`.

**Bean** — objekt, který spravuje Spring: vytvoří ho, uchová a rozdá tam, kde
je potřeba. „Publikovat bean“ = říct Springu „tenhle objekt dávej k dispozici“.

**Bucket** — pojmenovaný kontejner na S3, do kterého se ukládají objekty.
Obdoba disku nebo „kořenové složky“.

**Buffer / bufferování** — dočasné uložení dat, abychom s nimi mohli pracovat
víckrát nebo zjistit jejich velikost. FileForge bufferuje uploady, aby znal
jejich skutečnou délku ještě před zápisem.

**Content-Disposition** — HTTP hlavička, která prohlížeči říká „tenhle obsah
ulož jako soubor s tímto jménem“ místo „zobraz ho“. Bez ní by se stáhl soubor
pojmenovaný podle nesrozumitelného klíče.

**Content type / MIME typ** — označení druhu obsahu, např. `image/jpeg`,
`application/pdf`. Prohlížeč ho posílá při uploadu, ale je pod kontrolou
útočníka, takže se **ověřuje**, nevěří se mu.

**Continuation token / page token** — „záložka“ ve výpisu. Server řekne „tady
je 1000 klíčů a tohle je záložka“; s ní si příště vyžádáte pokračování.

**Credential chain** (AWS default credential chain) — řetěz míst, kde AWS SDK
hledá přihlašovací údaje, pokud je nezadáte: proměnné prostředí, system
properties, web identity token, SSO, profilový soubor, metadata kontejneru,
metadata instance. Právě díky němu fungují IAM role na ECS/EKS/EC2 bez toho,
aby kdokoli někam zapsal tajný klíč.

**Delimiter** — oddělovač ve výpisu, typicky `"/"`. Řekne S3 „nevypisuj vše do
hloubky, ale slož mi to, co je pod oddělovačem, do skupin“. Tak vznikne výpis
podobný obsahu složky.

**DI / Dependency Injection / injektování** — Spring vytvoří potřebné objekty
a předá je do konstruktoru, místo aby si je třída vyráběla sama. Proto stačí
napsat `class DocumentService(private val storage: FileStorage)` a `storage`
už je připravený.

**DataSize** — springový typ pro velikost. Umí `50MB`, `512KB` i prostý počet
bajtů, takže se v konfiguraci nemusí psát `52428800`.

**ETag** — kontrolní součet objektu, který vrací S3 po zápisu. FileForge ho
předává jako `StoredFile.checksum`.

**Fail-fast** — „selži hned“. Chybná konfigurace shodí aplikaci při startu
s jasnou zprávou, místo aby se projevila až za měsíc při prvním uploadu.

**Idempotentní operace** — druhé a další zavolání už nic nezmění. `delete()` je
idempotentní: smazat neexistující objekt není chyba (jen dostanete `false`).

**Invariant** — tvrzení, které musí platit pořád. Sekce 2 vypisuje deset
invariantů této knihovny; jsou to vlastnosti, které nesmí zmizet ani při
refaktoringu.

**Klíč (key)** — plná cesta objektu v bucketu, např.
`documents/2026/09/17/1f7a….pdf`. Na S3 neexistují skutečné složky; „složka“ je
jen část klíče před lomítkem.

**Magic bytes** — první bajty souboru, které prozrazují jeho skutečný formát.
PDF začíná `%PDF-`, PNG osmibajtovou signaturou. Kontrolou magic bytes se
pozná soubor, který se jen *tváří* jako PDF.

**Mock** — falešná implementace použitá v testu, která předstírá chování
skutečné. Testy používají knihovnu MockK pro `S3Client`.

**Multipart upload** — nahrávání po částech. S3 odmítne jedním požadavkem
zapsat víc než 5 GiB, takže se velký objekt musí poslat po částech a nakonec
„složit“.

**Objekt** — jedna uložená položka na S3 (obsah + metadata). Obdoba souboru.

**Path traversal** — útok, kdy se jméno souboru použije k útěku z určené
složky, např. `../../etc/passwd`. `FileNames.sanitize()` mu brání.

**Path-style access** — způsob, jakým se v URL adresuje bucket:
`http://host/bucket/klíč` (path-style) proti `http://bucket.host/klíč`
(virtual-hosted). Samohostované gatewaye obvykle potřebují path-style, AWS
preferuje virtual-hosted.

**Prefix** — začátek klíče, podle kterého se filtruje výpis. `list("photos/")`
vrátí vše, co začíná na `photos/`.

**Presigned URL** — odkaz s dočasným podpisem, který na omezenou dobu dovolí
stáhnout nebo nahrát objekt i tomu, kdo přihlašovací údaje k úložišti nemá.
Prohlížeč tak může načíst obrázek přímo z úložiště, aniž by data tekla přes
vaši aplikaci.

**RFC 7807 / ProblemDetail** — standardizovaný formát chybové JSON odpovědi
(`type`, `title`, `status`, `detail` a volitelná další pole). `ProblemDetail`
je jeho springová implementace.

**Sanitizace** — očištění vstupu od nebezpečných částí. U jména souboru
znamená odříznutí cest a vyhození znaků, které by mohly škodit.

**Single-pass stream** — proud dat, který lze přečíst jen jednou; po přečtení je
prázdný. Takové jsou sockety a tělo HTTP požadavku. `1.0.0` otevíralo stream
dvakrát, což u nich nefunguje.

**Spill** — „přetečení na disk“. Když je upload větší než povolený kus paměti,
zbytek se dopíše do dočasného souboru.

**SPI (Service Provider Interface)** — rozhraní, které **implementujete**. Vy
jste dodavatel, knihovna je klient a vaši implementaci volá. Přesný opak API.

> **Analogie:** API je zásuvka ve zdi — zapojíte se do ní a berete proud.
> SPI je předepsaný tvar vidlice — splníte ho, když chcete vyrobit nový
> spotřebič, aby ho zásuvka přijala.
>
> V FileForge: `FileStorage` je **API** (voláte `store()`), `StorageBackend` je
> **SPI** (implementujete `put()`, aby ho knihovna volala). Právě proto jsou to
> dva různé typy — kdyby to byl jeden, jako v `1.0.0`, nešlo by současně měnit
> úložiště konfigurací a vynucovat validaci. Viz sekce 1.

**Starter** — knihovna, která obsahuje auto-konfiguraci, takže se po přidání
závislosti „zapojí sama“. FileForge je starter.

**Stream** — proud dat čtený postupně, bez nutnosti mít ho celý v paměti.

**Testcontainers** — knihovna, která si pro test nastartuje Docker kontejner.
Integrační testy si takto zvednou skutečný S3 gateway.

**TTL (time to live)** — doba platnosti. U presigned URL doba, po kterou odkaz
funguje (výchozí 15 minut).

---

## 21. Referenční přehled funkcí — polopaticky

Co která funkce dělá, kdy ji použít a na co si dát pozor. Neznámý pojem najdete
v [slovníčku](#20-slovníček-pojmů).

### 21.1 `FileStorage` — to, co budete volat nejčastěji

#### `store(upload: FileUpload): StoredFile`

**Co dělá:** uloží soubor. Po cestě mu očistí jméno, změří skutečnou velikost,
zvaliduje obsah, vygeneruje klíč a zapíše ho do úložiště.

**Kdy použít:** když potřebujete plnou kontrolu — vlastní metadata, profil,
obsah z cesty na disku.

**Vrací:** `StoredFile` s vygenerovaným klíčem, očištěným jménem, content
typem, **skutečnou** velikostí, kontrolním součtem a časem. Do databáze si
uložte `key`; ostatní se dá později přečíst přes `metadata()`.

**Vyhodí:** `InvalidFileNameException` (z jména nezbylo nic použitelného),
`FileSizeExceededException`, `UnsupportedFileTypeException` (typ není na
whitelistu), `ContentMismatchException` (obsah neodpovídá typu),
`UnknownStorageProfileException` (profil není nakonfigurovaný).

**Pozor:** klíč **není** jméno souboru — generuje se. Když v `FileUpload`
nevyplníte `contentType`, knihovna ho detekuje z obsahu.

**Volte `ContentSource.Stream`.** Bufferuje se jen do
`fileforge.buffering.in-memory-threshold` (1 MB) a zbytek jde na disk, takže
20MB upload nikdy neleží celý v haldě. `ContentSource.Bytes` načte vše do
paměti — je pro obsah, který už tam je (vygenerovaný report, náhled). Zkratka
`store(fileName, bytes, …)` schválně neexistuje: dělala by z paměťově náročné
volby tu pohodlnou.

#### `store(file: MultipartFile, folder, profile?, metadata): StoredFile`

**Co dělá:** uloží soubor nahraný přes HTTP formulář.

**Kdy použít:** ve Spring MVC controlleru — tohle je ta nejčastější varianta:

```kotlin
fun upload(file: MultipartFile) = storage.store(file, folder = "documents")
```

**Pozor:** je to *extension funkce* (rozšiřující funkce) v balíčku
`net.mimochodek.fileforge.web`, takže se musí naimportovat:
`import net.mimochodek.fileforge.web.store`. Content type od prohlížeče se
**ověřuje** proti magic bytes, `file.size` je jen nápověda.

#### `read(key: String, block: (FileContent) -> T): T`

**Co dělá:** otevře objekt, předá ho vaší lambdě a **vždy ho zavře** — i když
lambda vyhodí výjimku.

**Kdy použít:** vždy, když čtete obsah. Jiná varianta není: nescoped `read(key)`
vracející otevřený `FileContent` byla zrušena, protože držela HTTP konexi
a první, kdo by ji zapomněl zavřít, by ji vyčerpal z poolu. Streamování do HTTP
odpovědi se dělá kopií uvnitř lambdy.

**Vyhodí:** `FileNotFoundStorageException`.

```kotlin
val text = storage.read(key) { it.stream.reader().readText() }
```

#### `readBytes(key: String): ByteArray`

**Co dělá:** přečte celý objekt do paměti a zavře stream.

**Pozor:** načte **vše**. U 2 GB souboru vám vyčerpá haldu. Pro velké objekty
použijte `read(key) { }` a čtěte po částech.

#### `metadata(key: String): FileMetadata`

**Co dělá:** zjistí informace o objektu **bez stahování obsahu** — původní
jméno, content type, velikost, kontrolní součet, čas změny.

**Kdy použít:** když skládáte HTTP odpověď a potřebujete hlavičky. Nebo když si
chcete ověřit, co v úložišti je.

**Proč je to důležité:** právě tohle vás zbavuje nutnosti držet si jméno, typ
a velikost souboru ve vlastní databázi.

#### `exists(key: String): Boolean`

**Co dělá:** řekne, jestli objekt existuje.

**Pozor:** nepoužívejte to jako pojistku před `delete()` — `delete()` už
existenci řeší sám a bylo by to volání navíc.

#### `delete(key: String): Boolean`

**Co dělá:** smaže objekt. Vrátí `true`, pokud tam byl, `false`, pokud už tam
nebyl.

**Kdy použít:** při skutečném mazání. Chcete-li spíš „odložit do archivu“,
podívejte se na [recept v sekci 18](#archivovat-místo-mazání).

**Pozor:** je idempotentní — druhé zavolání není chyba. Na S3 stojí **dvě
volání** (nejdřív se ověří existence, pak se maže), protože S3 sám neřekne,
jestli objekt existoval.

#### `deleteAll(keys: Collection<String>)`

**Co dělá:** smaže víc objektů najednou.

**Kdy použít:** když mažete entitu s mnoha přílohami. S3 zvládne 1000 klíčů
jedním požadavkem, takže tohle je řádově rychlejší než `delete()` v cyklu.

**Pozor:** selže-li kterýkoli klíč, vyhodí výjimku se jménem prvního
neúspěšného. Některé z dávky už ale mohly být smazané — počítejte s tím.

#### `list(prefix, limit, pageToken?, delimiter?): FilePage`

**Co dělá:** vypíše klíče začínající na `prefix`, po stránkách.

**Pozor:** **vždy** dostanete jen jednu stránku (výchozí 1000). Chcete-li vše,
musíte cyklit přes `nextPageToken`. Je to úmyslné — `1.0.0` vracelo všechno
a u velkého bucketu tím vyčerpalo paměť.

```kotlin
var page = storage.list("documents/", limit = 500)
while (true) {
    page.keys.forEach(::process)
    page = storage.list("documents/", limit = 500, pageToken = page.nextPageToken ?: break)
}
```

Zadáte-li `delimiter = "/"`, dostanete výpis jedné úrovně: v `keys` budou jen
klíče přímo pod prefixem a v `commonPrefixes` „podsložky“.

#### `downloadUrl(key, ttl, downloadAs?): URI`

**Co dělá:** vyrobí dočasný odkaz na stažení. Kdo ho má, může si objekt
stáhnout bez přihlašovacích údajů k úložišti — po dobu `ttl` (výchozí 15 minut).

**Kdy použít:** když chcete, aby si prohlížeč obrázek nebo PDF vzal **přímo
z úložiště** a data netekla přes vaši aplikaci.

**`downloadAs`:** nastaví hlavičku Content-Disposition, takže se soubor uloží
pod čitelným jménem místo pod vygenerovaným klíčem:

```kotlin
val name = storage.metadata(key).fileName
storage.downloadUrl(key, downloadAs = name)   // stáhne se jako "Quarterly_Report.pdf"
```

**Pozor — tři věci:**

Odkaz **neřeší autorizaci**. Ověřit, že *tenhle* uživatel na *tenhle* soubor smí,
musíte vy, ještě než odkaz vygenerujete.

Odkaz míří na **host a port úložiště** (`http://nas.local:7070/…`), takže
funguje jen pro toho, kdo na tu adresu dosáhne. Otázka tedy nezní „prohlížeč,
nebo ne", ale **kdo bajty stahuje**:

| stahuje | gateway jen v LAN | veřejné AWS / proxy |
|---|---|---|
| vaše Spring aplikace | funguje | funguje |
| jiný server na té LAN (Next.js BFF, worker) | **funguje** | funguje |
| prohlížeč koncového uživatele | nefunguje | funguje |

U serverového konzumenta na stejné síti je zisk konkrétní: dostane **časově
omezený přístup k jednomu objektu, aniž by kdy držel přihlašovací údaje k S3**.
Klíče i autorizační logika zůstávají ve Spring aplikaci, ven jde jen úzká
schopnost. Bajty ovšem pořád tečou přes server — jen přes jiný.

**TTL je kompromis mezi cacheovatelností a expozicí.** Odkaz, který se mění
s každým požadavkem, znemožňuje HTTP cache i cache `next/image`, protože obě
klíčují podle URL. Delší TTL to vyřeší a zároveň prodlouží okno, ve kterém
uniklý odkaz funguje.

> **Presigned PUT knihovna nenabízí.** Odkaz na *nahrání* by pustil prohlížeč
> zapisovat rovnou do úložiště, tedy mimo veškerou validaci, kvůli které
> knihovna existuje — velikost, typ ani magic bytes by nikdo nezkontroloval
> a klíč by si volil volající.


### 21.2 Pomocné funkce, které smíte volat sami

Všechny jsou veřejné a bez stavu, takže se dají použít samostatně.

| Funkce | Co dělá |
|---|---|
| `FileNames.extensionOf(name)` | Přípona malými písmeny bez tečky, nebo `null`. **Jediné, co knihovna z dodaného jména vezme.** Ověřuje si sama, že to přípona vůbec může být (jen písmena a číslice, max 16 znaků) — jméno k ní přichází přesně tak, jak ho dal volající. |
| `ContentTypeDetector.normalize(type)` | Sjednotí zápis typu: zahodí `; charset=…`, otrimuje, malá písmena. Používejte vždy před porovnáváním typů. |
| `ContentTypeDetector.detect(head, name)` | Uhodne content type. Magic bytes mají přednost před příponou (přípona je pod kontrolou útočníka). Nakonec `application/octet-stream`. |
| `MagicBytes.isKnown(type)` | Víme pro tento typ podpis? |
| `MagicBytes.matches(type, head)` | Odpovídají úvodní bajty tomuto typu? |
| `MagicBytes.detect(head)` | Který známý typ tyto bajty představují, nebo `null`. |
| `DefaultFileValidator.validate(candidate)` | Celá kontrola: velikost → typ → magic bytes, v tomto pořadí. |
| `DefaultFileValidator.validateSize/MimeType/MagicBytes` | Jednotlivé kontroly zvlášť, když potřebujete jen jednu. |
| `DefaultObjectKeyGenerator.generate(request)` | Vyrobí klíč podle nastavené strategie. |

### 21.3 `StorageBackend` — jen pro toho, kdo píše nový backend

Tohle je [SPI](#20-slovníček-pojmů) — těchto osm funkcí **implementujete**, knihovna
je volá. Vždy dostanete **přesný klíč**; nic negenerujte a nic nevalidujte, to
už proběhlo nad vámi.

| Funkce | Co má udělat |
|---|---|
| `providerName` | Krátké jméno do logů, např. `s3`. |
| `put(request)` | Zapiš. `request.contentLength` je už **pravdivá** délka. `request.fileName` ulož tak, aby ho `head()` vrátil nezměněný. |
| `get(key)` | Otevři obsah + metadata. Chybí-li, vyhoď `FileNotFoundStorageException`. |
| `head(key)` | Jen metadata, bez přenosu obsahu. |
| `exists(key)` | Existuje? |
| `delete(key)` | Smaž. Musí být idempotentní a vrátit `true`, jen když objekt existoval. |
| `deleteAll(keys)` | Smaž dávku; dávkuj, umí-li to úložiště. |
| `list(prefix, limit, pageToken, delimiter)` | Jedna stránka. Respektuj `limit` a vrať `nextPageToken`. |
| `presignGet(key, ttl, downloadAs)` | Dočasný odkaz na čtení. |

**Nepsané povinnosti:** přeložit všechny chyby úložiště do balíčku
`exception/` (nic vlastního nesmí uniknout) a nepřidávat do rozhraní defaultní
argumenty (viz invariant I8).

### 21.4 Vnitřní funkce — abyste se v kódu neztratili

Označené `internal`, konzument je nevidí. Sem se podívejte, když hledáte, kde
se něco děje.

| Funkce | Kde | Co dělá |
|---|---|---|
| `resolveContent(source, maxSize, threshold, tempDir)` | `internal/ResolvedContent.kt` | Převede vstup na obsah se **známou** velikostí a možností číst ho znovu. Tady se poprvé vynucuje limit velikosti. |
| `bufferStream(...)` | tamtéž | Nabufferuje stream: do limitu v paměti, nad ním do dočasného souboru. Přeruší čtení, jakmile se přeteče `maxSize`, aby se nepřátelský upload nedočítal do konce. |
| `ResolvedContent.openStream()` | tamtéž | Otevře obsah **znovu** — proto zvládneme single-pass streamy. |
| `call(action, notFoundKey) { }` | `internal/s3/S3StorageBackend.kt` | Obálka kolem každého volání AWS SDK. Překládá chyby, aby žádný AWS typ neunikl skrz abstrakci. |
| `mapped(action, e)` | tamtéž | Rozhoduje, na jakou výjimku chybu přeložit. Chyba bez HTTP odpovědi (nedostupná síť) → `StorageUnavailableException`, jinak `FileStorageException`. |
| `multipartPut(request)` | tamtéž | Nahrávání po částech nad 5 GiB. Při selhání upload **abortuje**, jinak by osiřelé části dál stály peníze za skladování. |
| `contentDisposition(fileName)` | tamtéž | Sestaví hlavičku pro stažení pod čitelným jménem, ve dvou variantách (ASCII pro staré klienty + UTF-8 pro přesné jméno). |
| `s3Metadata()` / `decodeFileName()` | tamtéž | Zakódují a dekódují původní jméno. S3 metadata jdou v HTTP hlavičkách a neunesou diakritiku, proto se jméno URL-enkóduje. |
| `userMetadata()` | tamtéž | Odfiltruje interní položky knihovny, aby konzument viděl jen svá metadata. |
| `BoundedInputStream` | `internal/s3/BoundedInputStream.kt` | Pohled na dalších N bajtů streamu. Jeho `close()` **záměrně nedělá nic** — podkladový stream je ještě potřeba pro další části uploadu. |

### 21.5 `FileForgeProblemDetailsHandler` — automatické chybové odpovědi

Volitelná součást (`fileforge.web.problem-details.enabled: true`), která
nahradí `@RestControllerAdvice`, jaký by si jinak napsala každá aplikace znovu.

**Jak to funguje:** `@RestControllerAdvice` je springový „odchytávač výjimek“ —
vyletí-li z controlleru výjimka, Spring najde metodu označenou
`@ExceptionHandler` pro její typ a její návratovou hodnotu pošle jako odpověď.
Zde tou hodnotou je `ProblemDetail`, tedy [RFC 7807](#20-slovníček-pojmů) JSON.

Sedm metod `handle()`, lišících se typem parametru:

| Výjimka | Status | Co přidá do JSON navíc |
|---|---|---|
| `FileNotFoundStorageException` | **404** Not Found | `key` |
| `FileSizeExceededException` | **413** Payload Too Large | `maxSize`, a `actualSize`, je-li známá |
| `UnsupportedFileTypeException` | **415** Unsupported Media Type | `contentType`, `allowedTypes` |
| `ContentMismatchException` | **415** Unsupported Media Type | `declaredContentType`, `detectedContentType` |
| `InvalidFileNameException` | **400** Bad Request | `fileName` |
| `StorageUnavailableException` | **503** Service Unavailable | — |
| `FileStorageException` (ostatní) | **500** Internal Server Error | — |

Výsledek pro příliš velký soubor:

```json
{
  "title": "Payload Too Large",
  "status": 413,
  "detail": "File size 9437184 bytes exceeds the maximum allowed size of 5242880 bytes",
  "maxSize": 5242880,
  "actualSize": 9437184
}
```

Klient se tak nemusí dohadovat z textu — `maxSize` si přečte jako číslo.

**Dvě věci na tom stojí za pozornost:**

**Poslední dvě větve úmyslně nic neprozradí.** U 503 a 500 se původní zpráva
**nepošle** — místo ní jdou obecné texty *„File storage is temporarily
unavailable“* a *„The file storage operation failed“*, a skutečná příčina se
zaloguje na `ERROR`. Je to proto, že tyto zprávy obsahují jména bucketů
a interních hostů (*„…bucket internal-prod“*, *„…nas:7070 refused“*), která
nemají u klienta co dělat. U zbylých pěti je zpráva bezpečná i užitečná, tam se
posílá. Hlídají to testy `…without leaking internals`.

**Řazení podle konkrétnosti.** Spring vybírá handler podle **nejbližšího**
typu, takže `FileNotFoundStorageException` chytí svou vlastní metodu, ne tu
obecnou pro `FileStorageException`. Přidáte-li novou výjimku a zapomenete pro
ni metodu, spadne do obecné 500 — technicky správně, ale zákazník nedostane
užitečnou informaci.

**Proč je to vypnuté defaultně:** knihovna nemá právo převzít aplikaci
zpracování chyb bez vyžádání. Máte-li vlastní advice, necháte to vypnuté
a mapování si uděláte po svém — tabulka výše vám řekne, jaké statusy jsou
rozumné.

### 21.6 Konfigurační pomocníci

| Funkce | Co dělá |
|---|---|
| `ProfileValidationProperties.isEmpty()` | Řekne, že profil nepřepisuje žádnou politiku — pak si nechá globální validátor včetně toho, který si dodal konzument. |
| `ProfileValidationProperties.mergedWith(global)` | Složí politiku profilu **pole po poli** nad globální. Nastavíte-li v profilu jen `max-file-size`, whitelist se zdědí. |
| `S3Properties.hasStaticCredentials` | Zadal uživatel oba klíče? Pokud ne, použije se AWS credential chain. |
| `FileForgeProperties.toStorageProfiles()` | Převede konfiguraci profilů na runtime podobu. |
| `ValidationProperties.toValidator()` | Vyrobí `DefaultFileValidator` z konfigurace. |
| `FilePage.hasMore` | Je ještě další stránka? (Totéž jako `nextPageToken != null`.) |
| `FileContent.close()` | Zavře stream a vrátí konexi do poolu. Volejte, nebo použijte `read(key) { }`. |
| `ContentSource.of(...)` | Pohodlné vyrobení vstupu z bajtů, streamu nebo cesty — hlavně pro volání z Javy. |

---

## Kam se podívat dál

| Otázka | Soubor |
|---|---|
| Jak to použít? | `README.md` |
| Co se změnilo proti `1.x` a proč? | `MIGRATION-2.0.md` |
| Proč je návrh takový, jaký je? | `ANALYSIS.md` |
| Co bylo původní zadání? | `assignment/library_prompt.md` |
| Jak se to vyvíjelo? | `git log` — commity jsou po fázích z `ANALYSIS.md` a každý vysvětluje své rozhodnutí |
