package com.qiheng.erp.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Result;
import co.elastic.clients.elasticsearch._types.VersionType;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.DeleteRequest;
import co.elastic.clients.elasticsearch.core.DeleteResponse;
import co.elastic.clients.elasticsearch.core.GetRequest;
import co.elastic.clients.elasticsearch.core.GetResponse;
import co.elastic.clients.elasticsearch.core.IndexRequest;
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import co.elastic.clients.elasticsearch.core.bulk.OperationType;
import co.elastic.clients.util.ObjectBuilder;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 不依赖外部 ES 的文档写入版本保护与批量部分失败映射单测。 */
class SearchDocumentServiceTest {

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void indexDocumentUsesExternalGteVersionAndWrapsIoFailure() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        SearchDocumentService service = new SearchDocumentService(client);
        Map<String, Object> document = Map.of("id", 1001L, "name", "库存周转率");

        service.indexDocument("ai_metric", "1001", document, 3L);

        ArgumentCaptor<Function> captor = ArgumentCaptor.forClass(Function.class);
        verify(client).index(captor.capture());
        Function<IndexRequest.Builder<Object>, ObjectBuilder<IndexRequest>> function = captor.getValue();
        IndexRequest request = function.apply(new IndexRequest.Builder<>()).build();
        assertThat(request.index()).isEqualTo("ai_metric");
        assertThat(request.id()).isEqualTo("1001");
        assertThat(request.version()).isEqualTo(3L);
        assertThat(request.versionType()).isEqualTo(VersionType.ExternalGte);
        assertThat(request.document()).isEqualTo(document);

        ArgumentCaptor<Function> secondCaptor = ArgumentCaptor.forClass(Function.class);
        service.indexDocument("ai_metric", "1002", document);
        verify(client, org.mockito.Mockito.times(2)).index(secondCaptor.capture());
        Function<IndexRequest.Builder<Object>, ObjectBuilder<IndexRequest>> noVersionFunction =
                secondCaptor.getAllValues().get(1);
        IndexRequest noVersion = noVersionFunction.apply(new IndexRequest.Builder<>()).build();
        assertThat(noVersion.version()).isNull();
        assertThat(noVersion.versionType()).isNull();

        when(client.index(any(Function.class))).thenThrow(new IOException("down"));
        assertThatThrownBy(() -> service.indexDocument("ai_metric", "1001", document, 1L))
                .isInstanceOf(SearchException.class)
                .hasMessageContainingAll("ai_metric", "1001", "IOException");
        assertThatThrownBy(() -> service.indexDocument("BAD INDEX", "1001", document))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.indexDocument("ai_metric", " ", document))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.indexDocument("ai_metric", "1001", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void bulkIndexSendsExternalGteVersionsAndReportsPartialFailures() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        BulkResponse response = BulkResponse.of(b -> b.errors(true).took(4).items(List.of(
                BulkResponseItem.of(i -> i.operationType(OperationType.Index).index("ai_metric")
                        .id("1").status(201).result("created")),
                BulkResponseItem.of(i -> i.operationType(OperationType.Index).index("ai_metric")
                        .id("2").status(409)
                        .error(e -> e.type("version_conflict_engine_exception").reason("version conflict"))),
                BulkResponseItem.of(i -> i.operationType(OperationType.Index).index("ai_metric")
                        .id(null).status(500)))));
        when(client.bulk(any(Function.class))).thenReturn(response);
        SearchDocumentService service = new SearchDocumentService(client);
        List<SearchDocumentService.IndexedDocument> documents = List.of(
                new SearchDocumentService.IndexedDocument("1", Map.of("id", 1L), 2L),
                new SearchDocumentService.IndexedDocument("2", Map.of("id", 2L), 1L),
                new SearchDocumentService.IndexedDocument("3", Map.of("id", 3L), 1L));

        SearchDocumentService.BulkResult result = service.bulkIndex("ai_metric", documents, true);

        assertThat(result.total()).isEqualTo(3);
        assertThat(result.hasFailures()).isTrue();
        assertThat(result.failures()).extracting(SearchDocumentService.BulkFailure::id)
                .containsExactly("2", "3");
        assertThat(result.failures()).extracting(SearchDocumentService.BulkFailure::reason)
                .anyMatch(reason -> reason.contains("version_conflict_engine_exception")
                        && reason.contains("version conflict"))
                .anyMatch(reason -> reason.equals("HTTP 500"));
        ArgumentCaptor<Function> captor = ArgumentCaptor.forClass(Function.class);
        verify(client).bulk(captor.capture());
        Function<BulkRequest.Builder, ObjectBuilder<BulkRequest>> function = captor.getValue();
        BulkRequest request = function.apply(new BulkRequest.Builder()).build();
        assertThat(request.refresh().jsonValue()).isEqualTo("true");
        assertThat(request.operations()).hasSize(3);
        List<BulkOperation> operations = request.operations();
        assertThat(operations).allMatch(BulkOperation::isIndex);
        assertThat(operations.get(0).index().id()).isEqualTo("1");
        assertThat(operations.get(0).index().version()).isEqualTo(2L);
        assertThat(operations.get(0).index().versionType()).isEqualTo(VersionType.ExternalGte);
        assertThat(operations.get(2).index().id()).isEqualTo("3");
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void bulkIndexTreatsNotFoundAsFailureUnlikeBulkDelete() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        BulkResponse response = BulkResponse.of(b -> b.errors(false).took(2).items(List.of(
                BulkResponseItem.of(i -> i.operationType(OperationType.Index).index("ai_metric")
                        .id("1").status(404)))));
        when(client.bulk(any(Function.class))).thenReturn(response);
        SearchDocumentService service = new SearchDocumentService(client);

        SearchDocumentService.BulkResult result = service.bulkIndex("ai_metric",
                List.of(new SearchDocumentService.IndexedDocument("1", Map.of("id", 1L), 1L)));

        assertThat(result.failures()).singleElement().satisfies(failure -> {
            assertThat(failure.id()).isEqualTo("1");
            assertThat(failure.reason()).isEqualTo("HTTP 404");
        });
    }

    @Test
    void bulkMethodsHandleEmptyAndInvalidInputsWithoutCallingEs() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        SearchDocumentService service = new SearchDocumentService(client);
        SearchDocumentService.BulkResult emptyIndex = service.bulkIndex("ai_metric", List.of());
        SearchDocumentService.BulkResult emptyDelete = service.bulkDelete("ai_metric", List.of());
        assertThat(emptyIndex.total()).isZero();
        assertThat(emptyIndex.failures()).isEmpty();
        assertThat(emptyDelete.total()).isZero();
        assertThat(emptyDelete.failures()).isEmpty();
        assertThatThrownBy(() -> service.bulkIndex("ai_metric",
                java.util.Arrays.asList((SearchDocumentService.IndexedDocument) null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.bulkIndex("ai_metric",
                List.of(new SearchDocumentService.IndexedDocument(" ", Map.of(), 1L))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.bulkIndex("ai_metric",
                List.of(new SearchDocumentService.IndexedDocument("1", null, 1L))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.bulkDelete("ai_metric", java.util.Arrays.asList("1", null)))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(client);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void bulkDeleteMapsFailuresTreatsNotFoundAsSuccessAndSendsRefreshFlag() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        BulkResponse response = BulkResponse.of(b -> b.errors(true).took(2).items(List.of(
                BulkResponseItem.of(i -> i.operationType(OperationType.Delete).index("ai_metric")
                        .id("1").status(404)),
                BulkResponseItem.of(i -> i.operationType(OperationType.Delete).index("ai_metric")
                        .id("2").status(200)),
                BulkResponseItem.of(i -> i.operationType(OperationType.Delete).index("ai_metric")
                        .id("3").status(503).error(e -> e.type("unavailable").reason("busy"))))));
        when(client.bulk(any(Function.class))).thenReturn(response);
        SearchDocumentService service = new SearchDocumentService(client);

        SearchDocumentService.BulkResult result = service.bulkDelete("ai_metric", List.of("1", "2", "3"), false);

        assertThat(result.total()).isEqualTo(3);
        assertThat(result.failures()).singleElement().satisfies(failure -> {
            assertThat(failure.id()).isEqualTo("3");
            assertThat(failure.reason()).contains("unavailable", "busy");
        });
        ArgumentCaptor<Function> captor = ArgumentCaptor.forClass(Function.class);
        verify(client).bulk(captor.capture());
        Function<BulkRequest.Builder, ObjectBuilder<BulkRequest>> function = captor.getValue();
        BulkRequest request = function.apply(new BulkRequest.Builder()).build();
        assertThat(request.refresh().jsonValue()).isEqualTo("false");
        assertThat(request.operations()).allMatch(BulkOperation::isDelete);
        assertThat(request.operations()).extracting(op -> op.delete().id()).containsExactly("1", "2", "3");
        assertThat(request.operations()).extracting(op -> op.delete().index()).containsOnly("ai_metric");
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void getDocumentReturnsNullWhenNotFoundAndWrapsFailure() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        SearchDocumentService service = new SearchDocumentService(client);
        when(client.get(any(Function.class), eq(Map.class))).thenReturn(
                GetResponse.of(b -> b.index("ai_metric").id("1001").found(false)));
        assertThat(service.getDocument("ai_metric", "1001", Map.class)).isNull();
        when(client.get(any(Function.class), eq(Map.class)))
                .thenReturn(GetResponse.of(b -> b.index("ai_metric").id("1001").found(true)
                        .source(Map.of("name", "库存周转率"))));
        assertThat(service.getDocument("ai_metric", "1001", Map.class))
                .containsEntry("name", "库存周转率");
        when(client.get(any(Function.class), eq(Map.class))).thenThrow(new IOException("down"));
        assertThatThrownBy(() -> service.getDocument("ai_metric", "1001", Map.class))
                .isInstanceOf(SearchException.class).hasMessageContaining("IOException");
        assertThatThrownBy(() -> service.getDocument("ai_metric", "1001", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void deleteDocumentChecksResultAndMapsIoFailure() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        SearchDocumentService service = new SearchDocumentService(client);
        when(client.delete(any(Function.class))).thenReturn(DeleteResponse.of(b -> b
                .index("ai_metric").id("1001").version(1L).result(Result.Deleted)
                .shards(s -> s.total(1).successful(1).failed(0).skipped(0).failures(List.of()))));
        assertThat(service.deleteDocument("ai_metric", "1001")).isTrue();
        ArgumentCaptor<Function> captor = ArgumentCaptor.forClass(Function.class);
        verify(client).delete(captor.capture());
        Function<DeleteRequest.Builder, ObjectBuilder<DeleteRequest>> function = captor.getValue();
        DeleteRequest request = function.apply(new DeleteRequest.Builder()).build();
        assertThat(request.index()).isEqualTo("ai_metric");
        assertThat(request.id()).isEqualTo("1001");

        when(client.delete(any(Function.class))).thenReturn(DeleteResponse.of(b -> b
                .index("ai_metric").id("1001").version(1L).result(Result.NotFound)
                .shards(s -> s.total(1).successful(1).failed(0).skipped(0).failures(List.of()))));
        assertThat(service.deleteDocument("ai_metric", "1001")).isFalse();

        when(client.delete(any(Function.class))).thenThrow(new IOException("down"));
        assertThatThrownBy(() -> service.deleteDocument("ai_metric", "1001"))
                .isInstanceOf(SearchException.class).hasMessageContaining("IOException");
    }

    @Test
    void bulkIndexFromMapUsesMapKeysAsIdsAndOmitsVersion() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        BulkResponse response = BulkResponse.of(b -> b.errors(false).took(1).items(List.of(
                BulkResponseItem.of(i -> i.operationType(OperationType.Index).index("ai_metric")
                        .id("10").status(201)),
                BulkResponseItem.of(i -> i.operationType(OperationType.Index).index("ai_metric")
                        .id("20").status(201)))));
        when(client.bulk(any(Function.class))).thenReturn(response);
        SearchDocumentService service = new SearchDocumentService(client);
        SearchDocumentService.BulkResult result = service.bulkIndex("ai_metric",
                new java.util.LinkedHashMap<>(Map.of("10", Map.of("id", 10L), "20", Map.of("id", 20L))));
        assertThat(result.total()).isEqualTo(2);
        assertThat(result.failures()).isEmpty();
        ArgumentCaptor<Function> captor = ArgumentCaptor.forClass(Function.class);
        verify(client).bulk(captor.capture());
        @SuppressWarnings("unchecked")
        Function<BulkRequest.Builder, ObjectBuilder<BulkRequest>> function = captor.getValue();
        BulkRequest request = function.apply(new BulkRequest.Builder()).build();
        assertThat(request.refresh().jsonValue()).isEqualTo("false");
        List<String> ids = new ArrayList<>();
        for (BulkOperation operation : request.operations()) {
            ids.add(operation.index().id());
            assertThat(operation.index().version()).isNull();
        }
        assertThat(ids).containsExactlyInAnyOrder("10", "20");
    }

}
