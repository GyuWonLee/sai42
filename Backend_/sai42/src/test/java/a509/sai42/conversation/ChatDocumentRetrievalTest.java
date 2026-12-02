package a509.sai42.conversation;

import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.ApplicationEventPublisher;
import a509.sai42.company.api.CompanyDocumentIndexRecoveryRequested;
import a509.sai42.company.document.CompanyDocumentSearchQueryService;
import a509.sai42.company.document.CompanyDocumentSearchQueryService.Document;
import a509.sai42.integration.ai.index.DocumentSearchApiClient;
import tools.jackson.databind.json.JsonMapper;

class ChatDocumentRetrievalTest {
    UUID user=UUID.randomUUID(),company=UUID.randomUUID(),id=UUID.randomUUID(),notice=UUID.randomUUID();
    Document document=new Document(id,1,"a".repeat(64),"index-1","합성 자료.pdf","READY");
    CompanyDocumentSearchQueryService documents=mock(CompanyDocumentSearchQueryService.class);
    DocumentSearchApiClient client=mock(DocumentSearchApiClient.class);
    ApplicationEventPublisher events=mock(ApplicationEventPublisher.class);
    ChatDocumentRetrieval retrieval;
    Map<String,Object> room;
    @BeforeEach void setup() {
        var beans=new StaticListableBeanFactory();beans.addBean("client",client);
        retrieval=new ChatDocumentRetrieval(true,documents,beans.getBeanProvider(DocumentSearchApiClient.class),events,new JsonMapper());
        room=Map.of("company_id",company,"conversation_type","NOTICE","opportunity_id",notice);
        when(documents.allowed(user,company)).thenReturn(List.of(document));
        when(client.search(any(),any(),any(),anyString(),anyList())).thenReturn(List.of(row()));
    }
    Map<String,Object> row() {
        Map<String,Object> row=new LinkedHashMap<>();
        row.put("sourceType","COMPANY_DOCUMENT");row.put("resourceId",id.toString());row.put("contentVersion",1);
        row.put("evidenceId","idx-"+"b".repeat(64));row.put("text","인증 자료");row.put("blockId","b1");
        row.put("startOffset",0);row.put("endOffset",5);row.put("location",Map.of("page",1,"source","OCR"));return row;
    }
    @Test void searches_only_authorized_company_documents_and_preserves_original_location() {
        var result=retrieval.search(user,room,"인증");assertEquals(1,result.size());
        assertEquals("COMPANY_DOCUMENT",result.getFirst().get("sourceType"));assertEquals(Map.of("page",1,"source","OCR","blockId","b1","startOffset",0L,"endOffset",5L),result.getFirst().get("location"));
        verify(client).search(company,notice,null,"인증",List.of(id));assertTrue(retrieval.stillAllowed(user,room,result));
    }
    @Test void public_trial_general_and_disabled_do_not_read_company_allowlist() {
        retrieval.search(user,Map.of("chat_data_basis","PUBLIC_ONLY","conversation_type","NOTICE"),"인증");
        retrieval.search(user,Map.of("conversation_type","GENERAL"),"인증");
        var off=new ChatDocumentRetrieval(false,documents,null,events,new JsonMapper());off.search(user,room,"인증");
        verifyNoInteractions(documents,client,events);
    }
    @Test void empty_allowlist_is_never_global_search() {
        when(documents.allowed(user,company)).thenReturn(List.of());assertTrue(retrieval.search(user,room,"인증").isEmpty());verifyNoInteractions(client);
    }
    @Test void revoked_membership_stops_before_http() {
        when(documents.allowed(user,company)).thenThrow(new IllegalStateException("access denied"));
        assertThrows(IllegalStateException.class,()->retrieval.search(user,room,"인증"));verifyNoInteractions(client);
    }
    @Test void expiry_and_not_ready_emit_recovery_candidates_without_retrying_old_job() {
        for(var failure:List.of(new DocumentSearchApiClient.Failure(410,"RESULT_EXPIRED"),new DocumentSearchApiClient.Failure(409,"AI_INDEX_NOT_READY"))) {
            reset(client,events);when(client.search(any(),any(),any(),anyString(),anyList())).thenThrow(failure);
            assertSame(failure,assertThrows(DocumentSearchApiClient.Failure.class,()->retrieval.search(user,room,"인증")));
            verify(events).publishEvent(new CompanyDocumentIndexRecoveryRequested(company,List.of(
                new CompanyDocumentIndexRecoveryRequested.Target(id,1,"index-1")),failure.code()));
            verify(client,times(1)).search(any(),any(),any(),anyString(),anyList());
        }
    }
    @Test void recovery_listener_failure_preserves_original_search_error_without_retry() {
        var failure=new DocumentSearchApiClient.Failure(410,"RESULT_EXPIRED");
        when(client.search(any(),any(),any(),anyString(),anyList())).thenThrow(failure);
        doThrow(new IllegalStateException("listener failed")).when(events).publishEvent(any(Object.class));
        assertSame(failure,assertThrows(DocumentSearchApiClient.Failure.class,()->retrieval.search(user,room,"인증")));
        verify(events,times(1)).publishEvent(any(Object.class));
        verify(client,times(1)).search(any(),any(),any(),anyString(),anyList());
    }
    @Test void unrelated_errors_do_not_request_reparse() {
        when(client.search(any(),any(),any(),anyString(),anyList())).thenThrow(new DocumentSearchApiClient.Failure(404,"RESOURCE_NOT_FOUND"));
        assertThrows(DocumentSearchApiClient.Failure.class,()->retrieval.search(user,room,"인증"));verifyNoInteractions(events);
    }
    @Test void foreign_document_version_offsets_or_signed_location_are_rejected() {
        for(var entry:List.<Map.Entry<String,Object>>of(Map.entry("resourceId",UUID.randomUUID().toString()),
            Map.entry("contentVersion",2),Map.entry("startOffset",-1),Map.entry("endOffset",1),
            Map.entry("location",Map.of("signedUrl","https://invalid.example")),Map.entry("sourceType","NOTICE_DOCUMENT"))) {
            var row=row();row.put(entry.getKey(),entry.getValue());when(client.search(any(),any(),any(),anyString(),anyList())).thenReturn(List.of(row));
            assertEquals("AI_SEARCH_RESPONSE_INVALID",assertThrows(DocumentSearchApiClient.Failure.class,()->retrieval.search(user,room,"인증")).code());
        }
    }
    @Test void deletion_version_refresh_or_index_state_change_withdraws_old_sources() {
        var previous=retrieval.search(user,room,"인증");
        for(var state:List.of(List.<Document>of(),List.of(new Document(id,2,document.fileHash(),"index-1",document.title(),"READY")),
            List.of(new Document(id,1,document.fileHash(),"index-2",document.title(),"READY")),
            List.of(new Document(id,1,document.fileHash(),"index-1",document.title(),"QUEUED")))) {
            when(documents.allowed(user,company)).thenReturn(state);assertFalse(retrieval.stillAllowed(user,room,previous));
        }
    }
}
