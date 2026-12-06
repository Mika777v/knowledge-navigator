package com.example.knavi.intelligence.application;

import com.example.knavi.intelligence.QueryEmbedder;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/**
 * 質問を ai-service でベクトルにする。ai-service の設定（モデル・次元）は検索のたびに聞かず、しばらく覚えておく。
 *
 * <p>今のモデルの行を作り終えていない（モデルを替えた直後など）ときは、意味検索を使わず空を返す
 * （ADR-0007 決定 6・ADR-0012 決定 3。#243）。作り終えたかも設定と一緒に覚え、覚える時間が過ぎたら確かめ直す。
 */
@Component
class AiQueryEmbedder implements QueryEmbedder {

    private static final Logger log = LoggerFactory.getLogger(AiQueryEmbedder.class);

    /** ai-service の設定と、そのモデルの行を作り終えたかを覚えておく時間（モデルを替えた・作り終えたら、この時間のうちに追いつく。仮決め: #243 Q2） */
    static final Duration INFO_TTL = Duration.ofMinutes(1);

    private final AiClient ai;
    private final EmbeddingStore store;
    private final Clock clock;
    private volatile CachedInfo cached;

    @Autowired
    AiQueryEmbedder(AiClient ai, EmbeddingStore store) {
        this(ai, store, Clock.systemUTC());
    }

    /** テストで時刻を進めるため */
    AiQueryEmbedder(AiClient ai, EmbeddingStore store, Clock clock) {
        this.ai = ai;
        this.store = store;
        this.clock = clock;
    }

    @Override
    public Optional<QueryEmbedding> embed(String question) {
        if (question == null || question.isBlank()) {
            return Optional.empty();
        }
        try {
            CachedInfo current = info();
            AiServiceInfo info = current.info();
            if (info.dims() != EmbeddingSyncService.DIMS || !current.ready()) {
                // 次元が違う・今のモデルの行を作り終えていない（作り直しの途中で一部の行だけを比べない）
                return Optional.empty();
            }
            float[] vector = ai.embedQuery(question);
            if (vector.length != EmbeddingSyncService.DIMS) {
                return Optional.empty();
            }
            return Optional.of(new QueryEmbedding(info.model(), vector));
        } catch (AiClient.AiServiceException e) {
            // 質問の中身はログに出さない
            log.warn("ai-service に繋がらないため、キーワード検索だけで返します: {}", e.getMessage());
            return Optional.empty();
        } catch (DataAccessException e) {
            // 作り終えたかを確かめられない（#243）。意味検索を使わずに続ける
            log.warn("ベクトルを作り終えたかを確かめられないため、キーワード検索だけで返します: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private CachedInfo info() {
        CachedInfo current = cached;
        Instant now = clock.instant();
        if (current == null || now.isAfter(current.expiresAt())) {
            AiServiceInfo info = ai.info();
            boolean ready = info.dims() == EmbeddingSyncService.DIMS && store.hasModel(info.model());
            if (!ready && info.dims() == EmbeddingSyncService.DIMS && (current == null || current.ready())) {
                log.info("モデル {} のベクトルを作り終えていないため、作り終えるまでキーワード検索だけで返します", info.model());
            } else if (ready && current != null && !current.ready()) {
                log.info("モデル {} のベクトルを作り終えたため、意味検索を使います", info.model());
            }
            current = new CachedInfo(info, ready, now.plus(INFO_TTL));
            cached = current;
        }
        return current;
    }

    private record CachedInfo(AiServiceInfo info, boolean ready, Instant expiresAt) {}
}
