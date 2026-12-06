package com.example.knavi.intelligence.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AiQueryEmbedderTest {

    AiClient ai = mock(AiClient.class);
    EmbeddingStore store = mock(EmbeddingStore.class);
    MutableClock clock = new MutableClock();
    AiQueryEmbedder embedder = new AiQueryEmbedder(ai, store, clock);

    @BeforeEach
    void setUp() {
        when(store.hasModel(anyString())).thenReturn(true);
    }

    @Test
    void returnsTheModelAndVectorAndRemembersTheInfoForAWhile() {
        when(ai.info()).thenReturn(new AiServiceInfo("ollama", "bge-m3", 1024, false));
        when(ai.embedQuery(anyString())).thenReturn(new float[1024]);

        var first = embedder.embed("結婚したら");
        embedder.embed("育休はいつまで");

        assertThat(first).hasValueSatisfying(e -> assertThat(e.model()).isEqualTo("bge-m3"));
        verify(ai, times(1)).info();

        clock.advance(AiQueryEmbedder.INFO_TTL.plusSeconds(1));
        embedder.embed("出張の精算");
        verify(ai, times(2)).info();
    }

    @Test
    void whileTheCurrentModelIsNotCompleteItGivesNothingAndComesBackWhenDone() {
        // モデルを替えた直後: 新しいモデルの行がまだ無い（作り直しの途中。#243）
        when(ai.info()).thenReturn(new AiServiceInfo("openai", "text-embedding-3-small", 1024, true));
        when(store.hasModel("text-embedding-3-small")).thenReturn(false);
        when(ai.embedQuery(anyString())).thenReturn(new float[1024]);

        assertThat(embedder.embed("結婚したら")).isEmpty();
        // 意味検索に使わない質問は ai-service に送らない
        verify(ai, never()).embedQuery(anyString());

        // 作り終えても、覚えている間はキーワード検索だけ（仮決め: #243 Q2）
        when(store.hasModel("text-embedding-3-small")).thenReturn(true);
        assertThat(embedder.embed("結婚したら")).isEmpty();
        verify(store, times(1)).hasModel("text-embedding-3-small");

        // 覚える時間が過ぎたら確かめ直し、意味検索に戻る
        clock.advance(AiQueryEmbedder.INFO_TTL.plusSeconds(1));
        assertThat(embedder.embed("結婚したら"))
                .hasValueSatisfying(e -> assertThat(e.model()).isEqualTo("text-embedding-3-small"));
    }

    @Test
    void aiServiceFailureGivesNothing() {
        when(ai.info()).thenThrow(new AiClient.AiServiceException("refused", null));

        assertThat(embedder.embed("結婚したら")).isEmpty();
    }

    @Test
    void otherDimensionsGiveNothing() {
        when(ai.info()).thenReturn(new AiServiceInfo("openai", "text-embedding-3-large", 3072, true));

        assertThat(embedder.embed("結婚したら")).isEmpty();
    }

    @Test
    void blankQuestionGivesNothing() {
        assertThat(embedder.embed(" ")).isEmpty();
    }

    static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-10-27T00:00:00Z");

        void advance(java.time.Duration d) {
            now = now.plus(d);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
