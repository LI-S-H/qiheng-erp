package com.qiheng.erp.search.rerank;

import lombok.Builder;

import java.util.ArrayList;
import java.util.List;

/**
 * 重排请求。
 */
@Builder
public final class RerankRequest {
    private final String query;
    private final List<RerankCandidate> candidates;
    private final String model;

    public RerankRequest(String query, List<RerankCandidate> candidates, String model) {
        this.query = query;
        this.candidates = candidates == null ? List.of() : List.copyOf(candidates);
        this.model = model;
    }

    public String query() {
        return query;
    }

    public List<RerankCandidate> candidates() {
        return candidates;
    }

    public String model() {
        return model;
    }

    /** 允许调用方通过 Builder 追加候选。 */
    public static class RerankRequestBuilder {
        private List<RerankCandidate> candidates = new ArrayList<>();

        public RerankRequestBuilder candidate(RerankCandidate candidate) {
            if (candidate != null) {
                candidates.add(candidate);
            }
            return this;
        }

        public RerankRequestBuilder candidates(List<RerankCandidate> values) {
            this.candidates = values == null ? new ArrayList<>() : new ArrayList<>(values);
            return this;
        }
    }
}
