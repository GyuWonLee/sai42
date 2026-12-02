package a509.sai42.conversation;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;
import java.util.stream.Stream;
import org.springframework.beans.factory.ObjectProvider;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.document.DocumentQueryService;
import a509.sai42.notice.basic.NoticeChatQueryService;
import a509.sai42.common.exception.*;

class ChatToolsTest {
    @Test @SuppressWarnings("unchecked") void unavailable_empty_and_failure_are_distinct() {
        var members=mock(MembershipQueryService.class);var adapter=mock(ChatLookupProvider.class);
        ObjectProvider<ChatLookupProvider> adapters=mock(ObjectProvider.class);
        var tools=new ChatTools(members,mock(NoticeChatQueryService.class),mock(DocumentQueryService.class),adapters);
        UUID user=UUID.randomUUID(),company=UUID.randomUUID();
        when(adapters.orderedStream()).thenAnswer(i->Stream.empty());
        assertEquals("UNAVAILABLE",tools.lookup(user,company,"추천").getFirst().get("status"));
        when(adapters.orderedStream()).thenAnswer(i->Stream.of(adapter));when(adapter.supports(any())).thenReturn(true);
        when(adapter.lookup(user,company,ChatLookupProvider.Topic.RECOMMENDATIONS)).thenReturn(new ChatLookupProvider.Outcome(ChatLookupProvider.Status.EMPTY,List.of()));
        assertEquals("EMPTY",tools.lookup(user,company,"추천").getFirst().get("status"));
        when(adapter.lookup(user,company,ChatLookupProvider.Topic.RECOMMENDATIONS)).thenThrow(new IllegalStateException("private details"));
        assertEquals("FAILED",tools.lookup(user,company,"추천").getFirst().get("status"));
    }
    @Test @SuppressWarnings("unchecked") void authorization_precedes_any_lookup() {
        var members=mock(MembershipQueryService.class);ObjectProvider<ChatLookupProvider> adapters=mock(ObjectProvider.class);
        var tools=new ChatTools(members,mock(NoticeChatQueryService.class),mock(DocumentQueryService.class),adapters);
        doThrow(new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED)).when(members).requireConnectedMember(any(),any());
        assertThrows(BusinessException.class,()->tools.lookup(UUID.randomUUID(),UUID.randomUUID(),"추천"));verifyNoInteractions(adapters);
    }
    @Test @SuppressWarnings("unchecked") void generic_public_search_uses_public_list_without_company_tools() {
        var members=mock(MembershipQueryService.class);var notices=mock(NoticeChatQueryService.class);var documents=mock(DocumentQueryService.class);
        ObjectProvider<ChatLookupProvider> adapters=mock(ObjectProvider.class);
        UUID user=UUID.randomUUID(),company=UUID.randomUUID();
        when(notices.search(user,"")).thenReturn(List.of(Map.of("id",UUID.randomUUID().toString(),"title","공개 공고","status","OPEN")));
        var result=new ChatTools(members,notices,documents,adapters).lookupPublic(user,company,"공개 공고를 찾아주세요.");
        assertEquals("OK",result.getFirst().get("status"));verify(notices).search(user,"");verify(members).requirePublicViewer(user,company);verifyNoInteractions(documents,adapters);
    }
    @Test void bounded_lookup_contract_rejects_secret_titles_and_false_empty() {
        assertThrows(RuntimeException.class,()->new ChatLookupProvider.Item(UUID.randomUUID(),"api_key=private"));
        assertThrows(IllegalArgumentException.class,()->new ChatLookupProvider.Outcome(ChatLookupProvider.Status.OK,List.of()));
    }
}
