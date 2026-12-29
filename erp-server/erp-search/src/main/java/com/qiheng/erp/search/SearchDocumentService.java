package com.qiheng.erp.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch._types.Result;
import co.elastic.clients.elasticsearch._types.VersionType;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.DeleteResponse;
import co.elastic.clients.elasticsearch.core.GetResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 文档增删改查与批量写入。仅供可信后台服务调用。
 *
 * <p>传入版本文档时使用 external_gte，拒绝旧版本覆盖新版本；稳定 ID 保证重复写入幂等。</p>
 */
public final class SearchDocumentService {

    private final ElasticsearchClient client;

    public SearchDocumentService(ElasticsearchClient client) {
        this.client = client;
    }

    /** 写入或替换文档。 */
    public void indexDocument(String index, String id, Object document) {
        indexDocument(index, id, document, null);
    }

    /** 写入或替换文档；version 非空时拒绝旧版本覆盖。 */
    public void indexDocument(String index, String id, Object document, Long version) {
        String target = SearchIndexNames.require(index);
        requireId(id);
        if (document == null) {
            throw new IllegalArgumentException("文档内容不能为空");
        }
        try {
            client.index(request -> {
                request.index(target).id(id).document(document);
                if (version != null) {
                    request.version(version).versionType(VersionType.ExternalGte);
                }
                return request;
            });
        } catch (IOException | ElasticsearchException error) {
            throw new SearchException("文档写入失败 index=" + target + " id=" + id
                    + " errorType=" + error.getClass().getSimpleName(), error);
        }
    }

    /** 更新文档（全量替换），version 非空时拒绝旧版本覆盖。 */
    public void updateDocument(String index, String id, Object document, Long version) {
        indexDocument(index, id, document, version);
    }

    /** 读取文档，不存在时返回 null。 */
    public <T> T getDocument(String index, String id, Class<T> type) {
        return getDocument(index, id, type, true);
    }

    /** 读取文档并显式要求返回向量字段（ES 9 默认从 _source 排除 dense_vector）。 */
    public <T> T getDocumentWithVectors(String index, String id, Class<T> type) {
        return getDocument(index, id, type, false);
    }

    private <T> T getDocument(String index, String id, Class<T> type, boolean excludeVectors) {
        String target = SearchIndexNames.require(index);
        requireId(id);
        if (type == null) {
            throw new IllegalArgumentException("文档类型不能为空");
        }
        try {
            GetResponse<T> response = client.get(g -> {
                g.index(target).id(id);
                if (!excludeVectors) {
                    g.sourceExcludeVectors(false);
                }
                return g;
            }, type);
            return response.found() ? response.source() : null;
        } catch (IOException | ElasticsearchException error) {
            throw new SearchException("文档读取失败 index=" + target + " id=" + id
                    + " errorType=" + error.getClass().getSimpleName(), error);
        }
    }

    /** 删除单个文档；文档不存在时返回 false。 */
    public boolean deleteDocument(String index, String id) {
        return deleteDocument(index, id, null);
    }

    /** 带版本条件删除文档，拒绝旧版本同步任务删除新版本投影。 */
    public boolean deleteDocument(String index, String id, Long version) {
        String target = SearchIndexNames.require(index);
        requireId(id);
        try {
            DeleteResponse response = client.delete(d -> {
                d.index(target).id(id);
                if (version != null) {
                    d.version(version).versionType(VersionType.ExternalGte);
                }
                return d;
            });
            return response.result() != Result.NotFound;
        } catch (ElasticsearchException error) {
            if (error.status() == 404) {
                return false;
            }
            throw new SearchException("文档删除失败 index=" + target + " id=" + id
                    + " errorType=" + error.getClass().getSimpleName(), error);
        } catch (IOException error) {
            throw new SearchException("文档删除失败 index=" + target + " id=" + id
                    + " errorType=" + error.getClass().getSimpleName(), error);
        }
    }

    /** 批量写入简单文档，ID 为 Map 的 key。 */
    public BulkResult bulkIndex(String index, Map<String, ?> documents) {
        List<IndexedDocument> items = new ArrayList<>();
        if (documents != null) {
            documents.forEach((id, source) -> items.add(new IndexedDocument(id, source, null)));
        }
        return bulkIndex(index, items, false);
    }

    /** 批量写入带版本文档。 */
    public BulkResult bulkIndex(String index, List<IndexedDocument> documents) {
        return bulkIndex(index, documents, false);
    }

    /** 批量写入带版本文档，可显式等待刷新。 */
    public BulkResult bulkIndex(String index, List<IndexedDocument> documents, boolean refresh) {
        String target = SearchIndexNames.require(index);
        if (documents == null || documents.isEmpty()) {
            return new BulkResult(0, List.of());
        }
        List<String> ids = new ArrayList<>(documents.size());
        for (IndexedDocument document : documents) {
            if (document == null) {
                throw new IllegalArgumentException("批量文档项不能为空");
            }
            requireId(document.id());
            if (document.source() == null) {
                throw new IllegalArgumentException("批量文档内容不能为空 id=" + document.id());
            }
            ids.add(document.id());
        }
        try {
            BulkResponse response = client.bulk(b -> {
                b.refresh(refresh ? Refresh.True : Refresh.False);
                for (IndexedDocument document : documents) {
                    b.operations(op -> op.index(idx -> {
                        idx.index(target).id(document.id()).document(document.source());
                        if (document.version() != null) {
                            idx.version(document.version()).versionType(VersionType.ExternalGte);
                        }
                        return idx;
                    }));
                }
                return b;
            });
            return toBulkResult(response, ids, false);
        } catch (IOException | ElasticsearchException error) {
            throw new SearchException("批量写入失败 index=" + target
                    + " errorType=" + error.getClass().getSimpleName(), error);
        }
    }

    /** 批量删除文档，按失败项返回具体 ID 与原因。 */
    public BulkResult bulkDelete(String index, List<String> ids) {
        return bulkDelete(index, ids, false);
    }

    /** 批量删除文档，可显式等待刷新。 */
    public BulkResult bulkDelete(String index, List<String> ids, boolean refresh) {
        String target = SearchIndexNames.require(index);
        if (ids == null || ids.isEmpty()) {
            return new BulkResult(0, List.of());
        }
        for (String id : ids) {
            requireId(id);
        }
        try {
            BulkResponse response = client.bulk(b -> {
                b.refresh(refresh ? Refresh.True : Refresh.False);
                for (String id : ids) {
                    b.operations(op -> op.delete(d -> d.index(target).id(id)));
                }
                return b;
            });
            return toBulkResult(response, ids, true);
        } catch (IOException | ElasticsearchException error) {
            throw new SearchException("批量删除失败 index=" + target
                    + " errorType=" + error.getClass().getSimpleName(), error);
        }
    }

    /** 显式刷新索引，便于测试和同步后确认可见性。 */
    public void refresh(String index) {
        String target = SearchIndexNames.require(index);
        try {
            client.indices().refresh(r -> r.index(target));
        } catch (IOException | ElasticsearchException error) {
            throw new SearchException("刷新索引失败 index=" + target, error);
        }
    }

    private BulkResult toBulkResult(BulkResponse response, List<String> requestIds, boolean notFoundIsSuccess) {
        List<BulkFailure> failures = new ArrayList<>();
        int index = 0;
        for (var item : response.items()) {
            String id = item.id() != null ? item.id()
                    : index < requestIds.size() ? requestIds.get(index) : null;
            boolean notFound = notFoundIsSuccess && item.status() == 404;
            if (item.error() != null || (item.status() >= 300 && !notFound)) {
                String reason = item.error() == null ? "HTTP " + item.status()
                        : item.error().type() + ": " + item.error().reason();
                failures.add(new BulkFailure(id, reason));
            }
            index++;
        }
        return new BulkResult(response.items().size(), List.copyOf(failures));
    }

    private static void requireId(String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("文档 ID 不能为空");
        }
    }

    /** 带版本写入项。 */
    public record IndexedDocument(String id, Object source, Long version) {
    }

    /** 批量失败项。 */
    public record BulkFailure(String id, String reason) {
    }

    /** 批量操作结果。 */
    public record BulkResult(int total, List<BulkFailure> failures) {
        public boolean hasFailures() {
            return !failures.isEmpty();
        }
    }
}
