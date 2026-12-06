# 社内規程ナビで学ぶベクトル検索（意味検索）

このリポジトリの backend・ai-service・DB に実際にあるコードと SQL を教材にして、ベクトル検索（意味検索）の仕組みを、「ベクトルとは何か」から「このリポジトリでどう動いているか」まで順に読めるようにした教科書です。各章の終わりに練習問題（答えつき）があります。

> 対象: SQL と Java を少し読める人（ベクトル検索は知らなくてよい） ／ 題材: `backend/`・`ai-service/`・`docs/adr/` ／ 目安: 1 章 10〜20 分

引用しているコードは、2026-12 の main のものです（長いものは `…` で省いています）。決めた理由の正本は ADR（[ADR-0007](../adr/0007-pgvector.md)・[ADR-0012](../adr/0012-embedding-reconciliation.md) など）で、この資料はそれを「仕組みから」読めるようにするためのものです。

## 目次

- [0. はじめに：意味検索とは](#ch0)
- [1. ベクトルと Embedding（埋め込み）](#ch1)
- [2. キーワード検索と意味検索のちがい](#ch2)
- [3. このリポジトリでの流れ](#ch3)
- [4. 近さの測り方（コサイン距離）と索引（HNSW）](#ch4)
- [5. 権限で先に絞ってから探す](#ch5)
- [6. ハイブリッド検索：RRF で順位を合わせる](#ch6)
- [7. モデルの切り替えとベクトルの合わせ](#ch7)
- [8. オン・オフの設定と、AI が止まったとき](#ch8)
- [9. RAG（根拠付きの回答）との関係](#ch9)
- [10. 手元で確かめる](#ch10)
- [付録：用語と次に読むコード](#appendix)

---

<a id="ch0"></a>

## 0. はじめに：意味検索とは

社内規程ナビの検索は、もともと**キーワード検索**（質問の言葉が本文に含まれているかで探す）でした。たとえば「在宅勤務の手当」と聞けば、本文に「在宅勤務」「手当」を含む条が出ます。

ところが、人は規程と同じ言葉で質問してくれません。

- 「家で仕事をするときの補助はある？」（規程の言葉は「在宅勤務手当」）
- 「子どもが生まれたら休める？」（規程の言葉は「育児休業」）

言葉が一致しないので、キーワード検索では見つかりにくい。そこで、**言葉が違っても意味が近い文章**を探す仕組みを足しました。これが**意味検索**で、その中身が**ベクトル検索**です。

この資料で扱う流れを先に一言でまとめると、次のとおりです。

1. 条・FAQ・制度の文章を、AI のモデルで「数の並び（ベクトル）」に変えて DB にしまっておく
2. 質問も同じモデルでベクトルにする
3. 質問のベクトルに「向きが近い」ベクトルを DB から探す
4. その結果を、今までのキーワード検索の結果と合わせて1つの順位にする

---

<a id="ch1"></a>

## 1. ベクトルと Embedding（埋め込み）

### ベクトル＝数の並び

**ベクトル**は、ここでは単に「数をいくつか並べたもの」です。`(1, 1, 0)` は 3 つの数のベクトル（**3 次元**）です。Java なら `float[]`、SQL（pgvector）なら `vector` 型の値です。

### Embedding＝文章を「意味の座標」に置く

**Embedding（エンベディング、埋め込み）**は、文章をベクトルに変えること、またはそのベクトルのことです。変えるのは AI のモデル（このリポジトリでは **bge-m3**）で、大量の文章で「同じ意味の文章は近い場所に置く」ように学習してあります。

おもちゃの例で考えます。3 つの軸を「働く場所の話か」「お金の話か」「家族の話か」だとして、文章を置いてみます。

| 文章 | 働く場所 | お金 | 家族 |
|---|---|---|---|
| 在宅勤務手当の支給 | 0.9 | 0.8 | 0.0 |
| 家で仕事をするときの補助 | 0.8 | 0.7 | 0.1 |
| 育児休業の取り方 | 0.1 | 0.0 | 0.9 |

1 行目と 2 行目は言葉がほとんど違うのに、数は似ています。だから「数が近いか」を比べれば「意味が近いか」を比べられる、というのが意味検索の考え方です。

実際のモデルは、軸の意味を人が決めるのではなく、学習で自動的に決まります。軸の数も 3 ではなく **1024**（bge-m3 の場合）です。1つ1つの軸に人が読める意味はありませんが、「近い文章は近い場所に来る」という性質は同じです。

このリポジトリでは、次元は ai-service の設定と DB の列の型の両方で 1024 に決めています。

```python
# ai-service/app/config.py（抜粋）
embedding_model: str = "bge-m3"
# ベクトルの次元。DB の vector(1024) と同じにする（ADR-0007）
embedding_dims: int = 1024
```

### 練習問題 1

上のおもちゃの表に「出産したときのお祝い金」を置くとしたら、3 つの数はおよそどうなるでしょう。また、表のどの文章に近くなるでしょう。

<details><summary>答え</summary>

例えば `(0.0, 0.8, 0.9)`。お金の話で家族の話なので、お金と家族の軸が大きく、働く場所の軸は小さくなります。家族の軸が大きいので「育児休業の取り方」に、お金の軸も大きいので「在宅勤務手当の支給」にも少し近い、という位置になります（どちらにどれだけ近いかは、[4 章](#ch4)のコサイン類似度で数にできます）。

</details>

---

<a id="ch2"></a>

## 2. キーワード検索と意味検索のちがい

このリポジトリのキーワード検索は、PostgreSQL の **pg_bigm**（2 文字ずつに区切って「含むか」を速く調べる仕組み。[ADR-0002](../adr/0002-japanese-search-pg-bigm.md)）と、**Sudachi**（日本語の単語を辞書の「正規化形」にそろえる仕組み。「振り込まれ → 振り込む」「子ども → 子供」。[ADR-0011](../adr/0011-sudachi-normalized-search.md)）でできています。

```java
// backend/src/main/java/com/example/knavi/navigation/infrastructure/PgBigmSearchAdapter.java（抜粋）
String like = "(" + alias + ".search_text LIKE likequery(:t" + i + ") OR " + alias
        + ".search_norm LIKE likequery(:t" + i + "))";
```

| | キーワード検索（pg_bigm・Sudachi） | 意味検索（ベクトル検索） |
|---|---|---|
| 何を比べるか | 言葉（文字の並び）が含まれるか | 文章のベクトルの向きが近いか |
| 得意 | 規程の言葉そのまま・固有の名前・番号（「第12条」「慶弔見舞金」） | 言い換え・言葉のゆれ（「家で仕事」→「在宅勤務」、「子どもが生まれた」→「育児休業」） |
| 苦手 | 言い換え。Sudachi は表記ゆれ・活用はそろえられるが、別の言葉への言い換えはそろえられない | 短い固有の名前・番号・否定（「〜しない場合」）。どんな質問にも「一番近いもの」は必ずあるので、関係ない質問にも何か返してしまう |
| 理由が説明できるか | 「この語が一致した」と言える | 「意味が近い」としか言えない |

最後の行の「関係ない質問にも何か返す」を防ぐため、このリポジトリでは**似ている度合いが低いものは捨てます**（[4 章](#ch4)の `min-similarity`）。また、どちらかだけに頼らず、**両方の結果を合わせます**（[6 章](#ch6)）。

### 練習問題 2

次の質問は、キーワード検索と意味検索のどちらが見つけやすいでしょう。

1. 「慶弔見舞金規程 第3条」
2. 「親が亡くなったときにもらえるお金」

<details><summary>答え</summary>

1. キーワード検索。規程の名前と条番号がそのまま本文・見出しにあり、文字で一致します。意味検索は番号のちがい（第3条と第4条）を区別するのが苦手です。
2. 意味検索。規程の言葉は「弔慰金」「死亡」などで、「亡くなった」「もらえるお金」とは文字が一致しにくいからです。

</details>

---

<a id="ch3"></a>

## 3. このリポジトリでの流れ

意味検索には、**前もってベクトルを作っておく流れ**と、**質問のときに探す流れ**の2つがあります。

### 部品の分担

| 部品 | 役目 |
|---|---|
| backend（Spring Boot） | 何をベクトルにするか決める・DB に保存する・検索の SQL を投げる・権限を判定する |
| ai-service（FastAPI） | 文章を受け取ってベクトルにして返すだけ。DB には接続しない（[ADR-0006](../adr/0006-ai-service-stateless.md)） |
| Ollama | bge-m3 のモデルを動かす（ai-service の後ろ） |
| PostgreSQL + pgvector | ベクトルを `embeddings` 表に保存し、近いものを探す（[ADR-0007](../adr/0007-pgvector.md)） |

### ベクトルの置き場所：`embeddings` 表

```sql
-- backend/src/main/resources/db/migration/V10__embeddings.sql
CREATE TABLE embeddings (
  id            uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  source_type   varchar(20) NOT NULL,
  source_id     uuid NOT NULL,
  -- 長い条を区切ったときの番号（0 から）
  chunk_no      int NOT NULL DEFAULT 0,
  -- ベクトルを作ったモデル（ai-service の /v1/info の model）。検索は今のモデルの行だけを使う
  model         varchar(100) NOT NULL,
  -- ベクトルにした文章の SHA-256（16進）。変わったものだけ作り直す
  content_hash  char(64) NOT NULL,
  embedding     vector(1024) NOT NULL,
  created_at    timestamptz NOT NULL DEFAULT now(),
  UNIQUE (source_type, source_id, chunk_no, model),
  CONSTRAINT ck_embeddings_source_type CHECK (source_type IN ('SECTION', 'FAQ', 'PROGRAM')),
  CONSTRAINT ck_embeddings_chunk_no CHECK (chunk_no >= 0)
);
```

- `source_type` と `source_id` で「どの条（`SECTION`）・FAQ・制度（`PROGRAM`）のベクトルか」を指します
- `embedding vector(1024)` がベクトル本体（pgvector の型。1024 個の数）
- **公開範囲・所管部署などの権限の情報は持っていません。** 理由は [5 章](#ch5)

### 長い条は区切る（`chunk_no`）

モデルは長すぎる文章をうまくベクトルにできず、また1つの条に複数の話が入っていると意味がぼやけます。そこで長い本文は **700 字ずつ、前後 100 字を重ねて**区切り、どの部分にも**見出し（「文書名 > 条の見出し」）を先頭に付けて**からベクトルにします。区切った番号が `chunk_no` です。

```java
// backend/src/main/java/com/example/knavi/intelligence/domain/TextChunker.java（抜粋）
static final int SIZE = 700;
static final int OVERLAP = 100;

public static List<String> chunks(String header, String body) {
    String text = body == null ? "" : body.strip();
    String prefix = header == null || header.isBlank() ? "" : header.strip() + "\n";
    if (text.length() <= SIZE) {
        return List.of(prefix + text);
    }
    List<String> chunks = new ArrayList<>();
    for (int start = 0; start < text.length(); start += SIZE - OVERLAP) {
        int end = Math.min(start + SIZE, text.length());
        chunks.add(prefix + text.substring(start, end));
        …
```

重ねるのは、区切りの境目で文が切れても、どちらかの部分に文がまるごと入るようにするためです。

### 流れ 1：ベクトルを作る（定期的に合わせる）

backend のワーカーが 5 分おき（`knavi.embedding.sync-interval`）に、「今あるべきベクトル」と `embeddings` 表を見比べて、足りないもの・変わったものだけを作ります（[ADR-0012](../adr/0012-embedding-reconciliation.md)。詳しくは [7 章](#ch7)）。

```mermaid
sequenceDiagram
    participant W as backend の定期ワーカー
    participant DB as PostgreSQL
    participant AI as ai-service
    participant O as Ollama（bge-m3）
    W->>DB: 合わせの鍵を取る（ほかの台が合わせ中なら何もしない）
    W->>AI: GET /v1/info
    AI-->>W: model = bge-m3、dims = 1024
    W->>DB: 公開中の条・FAQ・制度（送ってよい公開範囲だけ）を読む
    W->>W: 見出しを付けて区切り、部分ごとに SHA-256 を出す
    W->>DB: 今ある行の content_hash を読む
    W->>DB: あるべきでない行を消す
    loop 足りない・変わった部分を 32 件ずつ
        W->>AI: POST /v1/embeddings（文章の一覧）
        AI->>O: POST /api/embed
        O-->>AI: ベクトルの一覧
        AI-->>W: model・dims・ベクトルの一覧
        W->>DB: embeddings に保存（あれば上書き）
    end
    W->>DB: 今のモデルでない行を消す（新しいモデルの行を作り終えてから。#243）
    Note over W,DB: ここまで1つのトランザクション。ほかの接続からは確定の瞬間にまとめて入れ替わって見える
```

### 流れ 2：質問のときに探す

```mermaid
sequenceDiagram
    participant U as 利用者の画面
    participant B as backend（HybridSearchAdapter）
    participant AI as ai-service
    participant DB as PostgreSQL
    U->>B: 質問「家で仕事をするときの補助は？」
    B->>DB: キーワード検索（pg_bigm。権限で絞った SQL）
    DB-->>B: キーワードの順位
    alt 意味検索がオンで、今のモデルの行を作り終えている
        B->>AI: POST /v1/embeddings（質問1件）
        AI-->>B: 質問のベクトル（1024 次元）
        B->>DB: ベクトル検索（権限で絞った SQL。制度・条・FAQ ごと）
        DB-->>B: 似ている順位（コサイン類似度つき）
        B->>B: RRF で2つの順位を合わせる
    end
    B->>DB: 検索ログ（mode = HYBRID または KEYWORD）
    B-->>U: 結果（制度・条・FAQ と窓口）
```

質問をベクトルにする部分は `AiQueryEmbedder` です。ai-service の設定（モデル名・次元）は検索のたびに聞かず、1 分間覚えておきます。そのモデルの行を作り終えたか（`embeddings` にそのモデルの行が1件でも見えるか）も一緒に覚え、作り終えていなければ意味検索を使わずキーワード検索だけで返します（モデルを替えた直後。[ADR-0012](../adr/0012-embedding-reconciliation.md) 決定 3・#243）。

```java
// backend/src/main/java/com/example/knavi/intelligence/application/AiQueryEmbedder.java（抜粋）
static final Duration INFO_TTL = Duration.ofMinutes(1);
…
AiServiceInfo info = info();
if (info.dims() != EmbeddingSyncService.DIMS) {
    return Optional.empty();
}
float[] vector = ai.embedQuery(question);
```

### 練習問題 3

1. 本文が 1500 字の条は、いくつの部分（`chunk_no`）に区切られるでしょう。`TextChunker` のコードから考えてください。
2. ベクトル検索の結果、同じ条の `chunk_no = 0` と `chunk_no = 1` が両方とも上位に来ました。画面には同じ条が2回出るでしょうか。

<details><summary>答え</summary>

1. 3 つ。区切りの開始位置は 0・600・1200 字目（`SIZE - OVERLAP` = 600 ずつ進む）で、それぞれ 0〜700・600〜1300・1200〜1500 字目になります。3 つ目で最後まで届くのでそこで止まります。
2. 出ません。`VectorSearchQueries.nearest` が、区切った部分ごとの行を「いちばん似ている部分」の1件にまとめます（`best.merge(row.id(), row, …)`）。そのため、条を探すときは区切りの数を見込んで多め（条の数の 3 倍。`CHUNKS_PER_SECTION = 3`）に取り出しています。

</details>

---

<a id="ch4"></a>

## 4. 近さの測り方（コサイン距離）と索引（HNSW）

### コサイン類似度：向きの近さ

2 つのベクトルの近さは、**向きがどれだけそろっているか**で測ります。これを**コサイン類似度**といい、

- 同じ向き → 1
- 直角（関係ない） → 0
- 反対向き → −1

になります。長さ（文章の長さなどで変わりやすい）は無視して、向きだけを比べるのがポイントです。

数値例（[1 章](#ch1)のように 3 次元で）:

| 比べるもの | 計算 | コサイン類似度 |
|---|---|---|
| 質問 `(1, 1, 0)` と A `(2, 2, 0)` | 向きが同じ（長さだけ 2 倍） | **1.0** |
| 質問 `(1, 1, 0)` と B `(0, 1, 1)` | (0 + 1 + 0) ÷ (√2 × √2) | **0.5** |
| 質問 `(1, 1, 0)` と C `(0, 0, 1)` | (0 + 0 + 0) ÷ … | **0.0** |

計算は「掛けて足したもの（内積）÷ それぞれの長さの積」です。A は長さが違っても向きが同じなので 1.0 になります。

pgvector では、`<=>` 演算子が**コサイン距離**（= 1 − コサイン類似度。小さいほど近い）を返します。このリポジトリの SQL は、距離で並べ、表示用に類似度へ戻しています。

```java
// backend/src/main/java/com/example/knavi/navigation/infrastructure/VectorSearchQueries.java（抜粋）
"SELECT f.id, NULL::uuid AS document_id, 1 - (e.embedding <=> CAST(:q AS vector)) AS similarity"
        + " FROM embeddings e JOIN faqs f ON f.id = e.source_id"
        + " WHERE e.source_type = 'FAQ' AND e.model = :model AND " + visible.sql(),
…
jdbc.sql(select + " ORDER BY e.embedding <=> CAST(:q AS vector) LIMIT :fetch")
```

似ていなさすぎるものは捨てます。境目は設定の `min-similarity`（既定 0.5）です。

```yaml
# backend/src/main/resources/application.yaml（抜粋）
knavi:
  search:
    vector:
      enabled: ${KNAVI_SEARCH_VECTOR_ENABLED:false}
      # ブロック（制度・条・FAQ）ごとに取り出すベクトル検索の上位の数（ADR-0007）
      limit: 50
      # これより似ていない（コサイン類似度が低い）ものは出さない。data/eval の評価で決める
      min-similarity: 0.5
```

### なぜ全件と比べないのか：HNSW

質問のベクトルを、表のすべての行と1つずつ比べれば、正確な順位が出ます。ただ 1 回の比較が 1024 回の掛け算なので、行が数万・数十万になると遅くなります。

そこで**近似最近傍探索**（だいたい一番近いものを速く探す方法）の索引を使います。このリポジトリでは **HNSW**（Hierarchical Navigable Small World）です。イメージは「近いもの同士を線でつないだ地図を、粗い地図から細かい地図へ何段か重ねたもの」で、粗い地図で大まかな場所に飛び、細かい地図で近所をたどって近いものを見つけます。すべてを見ないので速い代わりに、まれに本当の1位を取りこぼすことがあります（だから「近似」）。

```sql
-- backend/src/main/resources/db/migration/V10__embeddings.sql（抜粋）
CREATE INDEX idx_embeddings_hnsw_bge_m3 ON embeddings
  USING hnsw (embedding vector_cosine_ops) WHERE model = 'bge-m3';
```

- `vector_cosine_ops` は「コサイン距離で探す索引」という指定です（`<=>` と組で使う）
- `WHERE model = 'bge-m3'` は**部分索引**（その条件の行だけの索引）。モデルごとに別の索引にするためです（[7 章](#ch7)）

### 反復スキャン（`hnsw.iterative_scan`）が要る理由

HNSW の索引は、まず「近い順に一定の数（既定 40 件）」を取り出し、そのあとで SQL の `WHERE`（権限の条件など）で絞ります。もし近い 40 件のほとんどが「この人には見えない文書」だったら、絞った後に数件しか残りません。

pgvector 0.8 の**反復スキャン**を有効にすると、絞った後の件数が `LIMIT` に足りなければ、索引の続きを探し直してくれます。このリポジトリでは、検索の SQL の直前に、そのトランザクションの中だけ有効にしています。

```java
// VectorSearchQueries.nearest（抜粋）
// 閲覧条件で候補が減っても件数が足りなくならないよう、HNSW の反復スキャンを使う（このトランザクションの中だけ）
jdbc.sql("SELECT set_config('hnsw.iterative_scan', 'relaxed_order', true)")
        .query(String.class)
        .single();
```

`relaxed_order` は「探し直した分は、順番が少し前後してもよい」という指定です。このリポジトリは取り出した後に Java で類似度の順に並べ直しているので、順番の乱れは問題になりません。`set_config` の最後の `true` が「このトランザクションの中だけ」の意味です。

### 練習問題 4

1. 質問 `(1, 0, 0)` と D `(1, 1, 0)` のコサイン類似度はいくつでしょう。`min-similarity: 0.5` なら結果に残るでしょうか。
2. `ORDER BY e.embedding <=> CAST(:q AS vector)` を `ORDER BY e.embedding <=> CAST(:q AS vector) DESC` に変えると、何が起きるでしょう。

<details><summary>答え</summary>

1. 内積 1 ÷ (1 × √2) ≒ **0.707**。0.5 以上なので残ります。
2. 距離の大きい順、つまり**いちばん似ていない順**に並びます。`<=>` は距離（小さいほど近い）なので、近い順は昇順（`ASC`。書かなければ昇順）です。また、HNSW の索引は「近い順」にしか使えないので、全件を比べる遅い検索になります。

</details>

---

<a id="ch5"></a>

## 5. 権限で先に絞ってから探す

社内規程には、部署限定・管理職限定などの公開範囲があります。このリポジトリでは、**検索の前に SQL の WHERE で権限を絞る**と決めています（[ADR-0004](../adr/0004-permission-prefilter.md)。結果を出した後で消すと、件数や順位から「見えないものがある」ことが漏れるため）。

ベクトル検索も同じです。`embeddings` 表には権限の情報を持たせず、**検索のたびに元の表（条・文書・FAQ・制度）と結合して、キーワード検索と同じ `AccessPolicy` の条件で絞ります**。

```java
// VectorSearchQueries.programs（抜粋）
SqlPredicate visible = accessPolicy.readPredicate(scope, "programs", "p", Purpose.SEARCH);
return nearest(
        "SELECT p.id, NULL::uuid AS document_id, 1 - (e.embedding <=> CAST(:q AS vector)) AS similarity"
                + " FROM embeddings e JOIN programs p ON p.id = e.source_id"
                + " WHERE e.source_type = 'PROGRAM' AND e.model = :model AND " + visible.sql(),
        …
```

これが「ベクトルを同じ PostgreSQL に置く」と決めたいちばんの理由です（[ADR-0007](../adr/0007-pgvector.md)）。専用のベクトル DB（Qdrant など）に置くと、権限の情報をそちらにも写す必要があり、写すのが遅れた間は、見えてはいけない文書が検索に出てしまいます。同じ DB なら、権限が変わった瞬間からベクトル検索にも効きます。

もう一つの守りとして、**そもそもベクトルにしないもの**があります。下書き・`CONFIDENTIAL`（機密）・外部の AI に送ってはいけない公開範囲の文書は、`embeddings` に入れません（[ADR-0008](../adr/0008-llm-provider-abstraction.md)。ベクトルを作るために ai-service へ文章を送るため）。

```java
// backend/src/main/java/com/example/knavi/intelligence/application/EmbeddingSyncService.java（抜粋）
for (EmbeddingSource source : store.sources(visibilities(info))) {
```

### 練習問題 5

ベクトル検索の結果を先に 50 件取り出し、そのあと Java で「この人に見えないもの」を除く作りにすると、どんな問題が起きるでしょう。2 つ挙げてください。

<details><summary>答え</summary>

- 除いた分だけ件数が減り、上位に見えない文書が多いと結果がほとんど残らない（反復スキャンも効かない）
- 「除く前の件数」や順位の飛びから、見えない文書がある（その質問に関係する機密の規程がある）ことが推測できてしまう。ADR-0004 が避けたい漏れ方です。さらに、除く処理を書き忘れた API があると、そのまま漏れます

</details>

---

<a id="ch6"></a>

## 6. ハイブリッド検索：RRF で順位を合わせる

キーワード検索と意味検索は、得意な質問が違います（[2 章](#ch2)）。そこで両方を実行して、結果を**1つの順位にまとめます**。これを**ハイブリッド検索**といいます。

問題は、2 つの点数の尺度がまったく違うことです。キーワード検索の点数は「どの語がどこに一致したか」の重みの合計、ベクトル検索はコサイン類似度（0〜1）です。足し算しても意味がありません。

そこで **RRF（Reciprocal Rank Fusion）**を使います。点数は捨てて**順位だけ**を使い、それぞれの順位で「1 ÷ (60 + 順位)」を足します。

```java
// backend/src/main/java/com/example/knavi/navigation/domain/RankFusion.java（抜粋）
public static final int K = 60;

public static <T> Map<T, Double> fuse(List<List<T>> rankings) {
    Map<T, Double> scores = new LinkedHashMap<>();
    for (List<T> ranking : rankings) {
        for (int i = 0; i < ranking.size(); i++) {
            scores.merge(ranking.get(i), 1.0 / (K + i + 1), Double::sum);
        }
    }
    return scores;
}
```

### 数値例

| 順位 | キーワード検索 | ベクトル検索 |
|---|---|---|
| 1 | A | C |
| 2 | B | A |
| 3 | C | D |

| 結果 | 計算 | RRF の点数 | まとめた順位 |
|---|---|---|---|
| A | 1/61 + 1/62 | 0.03252 | 1 |
| C | 1/63 + 1/61 | 0.03227 | 2 |
| B | 1/62 | 0.01613 | 3 |
| D | 1/63 | 0.01587 | 4 |

- **両方に出たもの（A・C）が上に来ます。** 片方で 1 位でも、もう片方に出なければ、両方に中くらいの順位で出たものに負けやすい
- `K = 60` は「1 位と 2 位の差を小さくする」ための定数です（1/61 と 1/62 はほぼ同じ）。どちらか一方の 1 位だけで決まらないようにしています

### 点数の尺度をそろえる

RRF の点数（0.03 くらい）は、このリポジトリのほかの点数（辞書の一致・きっかけなど）と足し合わせるには小さすぎます。そこで `HybridSearchAdapter` は、RRF の最高点を「キーワード検索の1位の点数」に合わせて全体を伸ばします。

```java
// backend/src/main/java/com/example/knavi/navigation/infrastructure/HybridSearchAdapter.java（抜粋）
Map<UUID, Double> rrf = RankFusion.fuse(List.of(byKeyword, byVector));
double max = rrf.values().stream().mapToDouble(Double::doubleValue).max().orElse(1);
double scale = topKeywordScore == null ? weights.body() : topKeywordScore;
Map<UUID, Double> scores = new HashMap<>();
rrf.forEach((id, s) -> scores.put(id, scale * s / max));
```

上の例で、キーワード検索の 1 位（A）の点数が 10.0 なら、A = 10.0、C ≒ 9.92、B ≒ 4.96、D ≒ 4.88 になります。順位は変わらず、尺度だけがキーワード検索にそろいます。

制度・条・FAQ の**ブロックごとに別々に**合わせます（制度と条を1つの順位にはしない）。ベクトル検索に出た結果には `semantic = true` の印が付き、「意味検索でも近かった」ことが分かります。

### 練習問題 6

キーワード検索が「E（1 位）」だけ、ベクトル検索が「F（1 位）・E（2 位）」のとき、RRF の点数とまとめた順位を出してください。キーワード検索の 1 位の点数が 8.0 なら、尺度をそろえた後の F の点数はいくつでしょう。

<details><summary>答え</summary>

- E = 1/61 + 1/62 ≒ 0.03252（1 位）
- F = 1/61 ≒ 0.01639（2 位）
- 尺度をそろえると E = 8.0、F = 8.0 × 0.01639 ÷ 0.03252 ≒ **4.03**

</details>

---

<a id="ch7"></a>

## 7. モデルの切り替えとベクトルの合わせ

### ベクトルはモデルごとに別物

bge-m3 で作ったベクトルと、別のモデルで作ったベクトルは、同じ 1024 次元でも**軸の意味がまったく違う**ので、比べても意味がありません。そのため:

- `embeddings` の各行に、作ったモデルの名前（`model`）を持たせる
- 検索は「今のモデル」の行だけを見る（`WHERE e.model = :model`）。今のモデルは ai-service の `/v1/info` から取る
- 次元が 1024 でないモデルは保存も検索もしない（列の型が `vector(1024)` のため）

```java
// EmbeddingSyncService.syncOnce（抜粋）
AiServiceInfo info = ai.info();
if (info.dims() != DIMS) {
    // 次元の違うモデルは保存できない（マイグレーションで列を足す必要がある。ADR-0007）
    log.warn(…);
    return new SyncResult(0, 0, true);
}
String model = info.model();
int deleted = store.deleteOtherModels(model);
```

### 「ジョブ」ではなく「見比べて合わせる」

ベクトルを作り直す必要があるのは、条を直した・公開した・公開をやめた・モデルを替えた、などのときです。そのたびに「作り直しのジョブ」を積む作りにすると、積み忘れ・二重実行・失敗したジョブの後始末が問題になります。

そこでこのリポジトリは、**毎回 DB の今の状態から「あるべきベクトル」を計算し、`embeddings` 表と見比べて差だけ直す**作りにしました（[ADR-0012](../adr/0012-embedding-reconciliation.md)）。

- 変わったかどうかは、区切った文章の **SHA-256（`content_hash`）** で判定する。文章が同じならハッシュも同じなので作り直さない
- 足りない・ハッシュが変わった部分 → ai-service でベクトルにして保存（32 件ずつ。`knavi.embedding.batch-size`。ai-service は 1 回 64 件まで）
- あるべきでない行（元がない・公開をやめた・送ってよい範囲から外れた・今のモデルでない） → 消す
- 2 台の backend が同時に動いても、DB の**アドバイザリロック**（DB にある名前付きの鍵）で 1 台だけが合わせる
- 1 回の合わせは 1 つのトランザクション。途中で ai-service が落ちたら何も変えずに終わり、次の回にやり直す

```java
// EmbeddingSyncService.syncOnce（抜粋）
Map<ChunkKey, String> existing = store.hashes(model);
for (ChunkKey key : existing.keySet()) {
    if (!wanted.containsKey(key)) {
        // 元がない・公開をやめた・送ってよい範囲から外れた
        store.delete(key, model);
        deleted++;
    }
}

List<ChunkKey> changed = new ArrayList<>();
wanted.forEach((key, hash) -> {
    if (!hash.equals(existing.get(key))) {
        changed.add(key);
    }
});
```

HNSW の索引は `WHERE model = 'bge-m3'` の部分索引なので、別のモデルに替えるときは、そのモデルの部分索引をマイグレーションで足します（足さなくても検索は動きますが、全件と比べるので遅くなります）。

### 練習問題 7

管理者が、ある条の本文の誤字を1文字直して保存しました。次の合わせで何が起きるでしょう。その条が 3 つに区切られていて、誤字が 1 つ目の部分（0〜700 字目）だけにあった場合で答えてください。

<details><summary>答え</summary>

1 つ目の部分（`chunk_no = 0`）の文章が変わるので SHA-256 が変わり、その部分だけ ai-service でベクトルにし直して上書きします。誤字が 600〜700 字目（重なりの部分）にあれば 2 つ目の部分も変わるので、2 つが作り直しになります。変わっていない部分は作り直しません。

</details>

---

<a id="ch8"></a>

## 8. オン・オフの設定と、AI が止まったとき

意味検索は、設定 `knavi.search.vector.enabled` でオン・オフします（**既定はオフ**）。オフのときは、ベクトル検索もベクトルの合わせも動かず、キーワード検索だけの結果（意味検索を足す前と同じ結果）を返します。

```java
// HybridSearchAdapter.search（抜粋）
SearchCandidates byKeyword = keyword.search(question, terms, scope, limit);
if (!properties.enabled()) {
    return byKeyword;
}
Optional<QueryEmbedding> embedding = embedder.embed(question);
if (embedding.isEmpty()) {
    return byKeyword;
}
```

`make up-ai` で起動すると、環境変数でオンになります（ai-service と Ollama も一緒に起動します）。

```makefile
# Makefile（抜粋）
up-ai: .env ## AI の処理（ai-service）も含めて起動し、意味検索と根拠付き回答をオンにする（ADR-0006・0007・0013。止めるときは make down-ai）
	KNAVI_SEARCH_VECTOR_ENABLED=true KNAVI_ASSISTANT_ENABLED=true KNAVI_EMBEDDING_SYNC_INTERVAL=PT1M \
	  $(COMPOSE) --profile ai up -d --build --wait
```

**ai-service が止まっている・失敗したとき、または質問をベクトルにするのに 2 秒（`knavi.ai.query-timeout`）を超えたとき**は、`AiQueryEmbedder.embed` が空（`Optional.empty()`）を返し、キーワード検索だけで答えます。利用者には検索が使えなくなったようには見えません（**Graceful Degradation**＝一部が壊れても、機能を落として動き続けること。[ADR-0006](../adr/0006-ai-service-stateless.md)）。

```java
// AiQueryEmbedder.embed（抜粋）
} catch (AiClient.AiServiceException e) {
    // 質問の中身はログに出さない
    log.warn("ai-service に繋がらないため、キーワード検索だけで返します: {}", e.getMessage());
    return Optional.empty();
}
```

意味検索を使ったかどうかは、検索ログ（`search_logs` 表）の `mode` に残ります（使った → `HYBRID`、使わなかった → `KEYWORD`）。

```java
// backend/src/main/java/com/example/knavi/navigation/application/NavigationService.java（抜粋）
candidates.hybrid() ? Mode.HYBRID : Mode.KEYWORD))
```

この設定は消さない、と ADR-0007 で決めています。AI を使わない構成（`make up`）と、AI が止まったときに手で切り替えるためです。

### 練習問題 8

意味検索をオンにしているのに、検索ログの `mode` がずっと `KEYWORD` のままです。考えられる原因を 3 つ挙げてください。

<details><summary>答え</summary>

例えば次のようなものです。

- backend に `KNAVI_SEARCH_VECTOR_ENABLED=true` が渡っていない（`make up` で起動した・環境変数の名前の誤り）
- ai-service・Ollama が起動していない、またはモデル（bge-m3）の取り寄せが終わっていない（`AiQueryEmbedder` が空を返す。backend のログに「ai-service に繋がらないため…」が出る）
- ai-service のモデルの次元が 1024 でない（別のモデルを設定した）

ほかに、質問が空のときもベクトルにしません。

</details>

---

<a id="ch9"></a>

## 9. RAG（根拠付きの回答）との関係

**RAG（Retrieval-Augmented Generation）**は、「先に検索して根拠の文章を集め、それを AI に渡して回答を書かせる」仕組みです。このリポジトリの根拠付き回答（[ADR-0013](../adr/0013-rag-generation-model-and-delivery.md)）は、**この章までのハイブリッド検索の上位の条（最大 6 件。`knavi.assistant.max-passages`）を根拠に使います**（`AnswerService` が `NavigationService` の検索結果から取る）。つまり、意味検索は RAG の「探す」側の部品で、ここで良い条が上に来るほど回答も良くなります。回答を書く側（生成のモデル・根拠との照合）はこの資料では扱いません。

### 練習問題 9

意味検索をオフにすると、根拠付き回答にはどんな影響があるでしょう。

<details><summary>答え</summary>

根拠に使う条が、キーワード検索だけの上位になります。規程の言葉で聞かれた質問には影響が小さいですが、言い換えの質問では根拠の条が見つからず、「見つからない」と答えたり、関係の薄い条を根拠にしたりしやすくなります。

</details>

---

<a id="ch10"></a>

## 10. 手元で確かめる

### 起動とデータの投入

```bash
make up-ai     # ai-service・Ollama も起動し、意味検索をオンにする（初回はモデルの取り寄せで時間がかかる）
make seed      # ダミーデータを入れる
```

`make up-ai` では合わせの間隔が 1 分（`KNAVI_EMBEDDING_SYNC_INTERVAL=PT1M`）なので、少し待つとベクトルができます。

### SQL で `embeddings` を覗く

```bash
make psql
```

```sql
-- 種類・モデルごとの行の数
SELECT source_type, model, count(*) FROM embeddings GROUP BY 1, 2 ORDER BY 1;

-- 1 行の中身（ベクトルは長いので次元の数だけ）
SELECT source_type, source_id, chunk_no, left(content_hash, 8) AS hash, vector_dims(embedding) AS dims
FROM embeddings ORDER BY source_type, chunk_no DESC LIMIT 5;

-- ある FAQ に似ている行（学習用。権限で絞っていないので、ダミーデータでだけ試す）
WITH q AS (SELECT embedding FROM embeddings WHERE source_type = 'FAQ' LIMIT 1)
SELECT e.source_type, e.source_id, e.chunk_no, round((1 - (e.embedding <=> q.embedding))::numeric, 3) AS similarity
FROM embeddings e, q
ORDER BY e.embedding <=> q.embedding
LIMIT 5;
```

最後の SQL の 1 行目は、自分自身なので類似度が 1.000 になります。

### 意味検索を使ったかを見る

画面で「家で仕事をするときの補助は？」のような言い換えの質問をしてから:

```sql
SELECT mode, created_at FROM search_logs ORDER BY created_at DESC LIMIT 5;
```

`HYBRID` なら意味検索を使っています。`make down-ai` で ai-service を止めてから同じ質問をすると `KEYWORD` になり、結果はキーワード検索だけのものに戻ります（[8 章](#ch8)）。

### 評価で効果を測る

```bash
make eval-vector   # 意味検索をオンにした成績（ベクトルの合わせが終わるのを待ってから測る）
```

言い換えの質問のセット（`data/eval/paraphrase.yaml`）で、意味検索のオン・オフの成績を比べられます（基準値は `data/eval/baseline-paraphrase.json`）。

### 練習問題 10

`SELECT source_type, model, count(*) FROM embeddings GROUP BY 1, 2;` を流したら、0 行でした。何を確かめればよいでしょう。

<details><summary>答え</summary>

- `make up-ai` で起動したか（`make up` では意味検索がオフで、合わせも動かない）
- `make seed` でデータを入れたか、合わせの間隔（1 分）だけ待ったか
- backend のログに「ai-service の次元 … が 1024 と違う」や ai-service に繋がらないという警告が出ていないか
- ダミーデータの文書が `CONFIDENTIAL` や下書きばかりでないか（それらはベクトルにしない）

</details>

---

<a id="appendix"></a>

## 付録：用語と次に読むコード

| 用語 | 意味 |
|---|---|
| ベクトル | 数の並び。ここでは 1024 個の数 |
| Embedding（埋め込み） | 文章をベクトルに変えること・そのベクトル。意味の近い文章は近いベクトルになる |
| 次元 | ベクトルの数の個数（bge-m3 は 1024） |
| コサイン類似度 | 2 つのベクトルの向きの近さ（1 が同じ向き、0 が関係ない） |
| コサイン距離 | 1 − コサイン類似度。pgvector の `<=>` |
| pgvector | PostgreSQL でベクトルを保存・検索する拡張 |
| HNSW | 近いベクトルを速く探す索引（近似最近傍探索） |
| 反復スキャン | WHERE で絞って件数が足りないとき、索引の続きを探し直す pgvector の機能 |
| チャンク（区切り） | 長い本文を区切った部分。`chunk_no` |
| RRF | 順位だけを使って複数の検索結果を合わせる方法。1 ÷ (60 + 順位) の合計 |
| ハイブリッド検索 | キーワード検索と意味検索を合わせた検索 |
| RAG | 検索で集めた根拠を AI に渡して回答を書かせる仕組み |
| Graceful Degradation | 一部が壊れても、機能を落として動き続けること |

次に読むコード（上から順に）:

1. [`HybridSearchAdapter.java`](../../backend/src/main/java/com/example/knavi/navigation/infrastructure/HybridSearchAdapter.java) — 検索の入口。オン・オフ、RRF、尺度合わせ
2. [`VectorSearchQueries.java`](../../backend/src/main/java/com/example/knavi/navigation/infrastructure/VectorSearchQueries.java) — ベクトル検索の SQL。権限の絞り込み、反復スキャン、似た条の API
3. [`RankFusion.java`](../../backend/src/main/java/com/example/knavi/navigation/domain/RankFusion.java) — RRF
4. [`EmbeddingSyncService.java`](../../backend/src/main/java/com/example/knavi/intelligence/application/EmbeddingSyncService.java)・[`TextChunker.java`](../../backend/src/main/java/com/example/knavi/intelligence/domain/TextChunker.java) — ベクトルを作る・合わせる
5. [`AiQueryEmbedder.java`](../../backend/src/main/java/com/example/knavi/intelligence/application/AiQueryEmbedder.java) — 質問をベクトルにする
6. [`ai-service/app/api/embeddings.py`](../../ai-service/app/api/embeddings.py) — ai-service の `/v1/embeddings`
7. [`V10__embeddings.sql`](../../backend/src/main/resources/db/migration/V10__embeddings.sql) — 表と索引

決めた理由: [ADR-0004](../adr/0004-permission-prefilter.md)（権限で先に絞る）・[ADR-0006](../adr/0006-ai-service-stateless.md)（ai-service は DB を持たない）・[ADR-0007](../adr/0007-pgvector.md)（pgvector・HNSW・RRF・オン・オフ）・[ADR-0008](../adr/0008-llm-provider-abstraction.md)（送ってよい公開範囲）・[ADR-0012](../adr/0012-embedding-reconciliation.md)（ベクトルの合わせ）・[ADR-0013](../adr/0013-rag-generation-model-and-delivery.md)（根拠付き回答）
