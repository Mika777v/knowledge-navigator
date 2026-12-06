# トランザクションの見え方と、volatile で覚える値（#243）

## 何をしたか

埋め込みモデルを替えた直後、新しいモデルのベクトルを作り終える前に意味検索が走らないようにした（ADR-0007 決定 6・ADR-0012 決定 3）。
検索側（`AiQueryEmbedder`）は「今のモデルの行が1件でも見えるか」を確かめ、見えなければキーワード検索だけで返す。
合わせる側（`EmbeddingSyncService`）は、古いモデルの行を消すのを、新しいモデルの行を作り終えた後に回した。

## 実際のコード

```java
// EmbeddingSyncService（@Transactional の中）
// 新しいモデルの行を作り終えてから、古いモデルの行を消す（ADR-0007 決定 6。#243）
deleted += store.deleteOtherModels(model);
```

```java
// JdbcEmbeddingStore
return Boolean.TRUE.equals(jdbc.sql("SELECT EXISTS (SELECT 1 FROM embeddings WHERE model = :model)")
        .param("model", model)
        .query(Boolean.class)
        .single());
```

```java
// AiQueryEmbedder
private volatile CachedInfo cached;
private record CachedInfo(AiServiceInfo info, boolean ready, Instant expiresAt) {}
```

## Java・Spring・PostgreSQL 独特の動き

- **1つのトランザクションの中の変更は、確定（commit）するまでほかの接続から見えない。** PostgreSQL の既定の分離レベル（READ COMMITTED）では、ほかの接続は確定した行だけを読む。`syncOnce` は `@Transactional` なので、何百件 `INSERT` しても、検索側からは「0件」か「全部」のどちらかにしか見えない。だから「1件でも見えれば作り終えた」と言える。逆に、合わせを何回かに分けて確定するように変えると、この判断は成り立たない（ADR-0012 に書いた）
- **`@Transactional` は Spring が作る代理（プロキシ）を通したときだけ効く。** スケジューラーから `service.syncOnce()` と別の Bean のメソッドとして呼ぶので効く。同じクラスの中から `this.syncOnce()` と呼ぶと、トランザクションが始まらない（TypeScript・Python には無い、Spring 独特のはまりどころ）
- **消す順番を後ろにしても、確定した後の結果は同じ。** それでも変えたのは、途中で失敗したときに古い行が残ることをコードの順番でも示し、合わせを分けるように変えたときに一部の行だけで検索しないようにするため
- **`volatile` のフィールドに、変わらない record をまるごと入れ替える。** 検索は複数のスレッドから同時に呼ばれる。`volatile` にすると、あるスレッドが入れた新しい値がほかのスレッドからすぐ見える。中身を1項目ずつ書き換えるのではなく、`CachedInfo`（record は作った後に変えられない）を1回の代入で入れ替えるので、「モデルは新しいのに ready は古い」という混ざった状態を読むことがない。同時に2つのスレッドが期限切れに気づいて2回 DB を見ることはあるが、結果は同じなので困らない
- **Mockito の `when(...)` は、より後に書いたものが優先される。** テストでは `@BeforeEach` で `hasModel(anyString())` を true にしておき、テストの中で `hasModel("text-embedding-3-small")` だけ false に上書きしている

## 手元で確かめる方法

```bash
cd backend && ./gradlew test --tests '*AiQueryEmbedderTest' --tests '*EmbeddingSyncTests'
```

`EmbeddingSyncTests` は Testcontainers で PostgreSQL を動かすので Docker が要る（CI でも流れる）。
