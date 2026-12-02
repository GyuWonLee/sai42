package a509.sai42.conversation;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.MembershipQueryService;
import tools.jackson.databind.json.JsonMapper;

/** The notice-open warm-up runs only for connected company members; other callers are rejected before any work. */
class ConversationNoticeWarmTest {
    final MembershipQueryService members=mock(MembershipQueryService.class);
    final ChatNoticeWarmup warmup=mock(ChatNoticeWarmup.class);
    final UUID user=UUID.randomUUID(), company=UUID.randomUUID(), notice=UUID.randomUUID();
    ConversationService service() {
        var service=new ConversationService(mock(JdbcClient.class),members,mock(ChatSources.class),mock(ChatProvider.class),new JsonMapper(),
            mock(PlatformTransactionManager.class),mock(ChatTools.class),100000,500000);
        service.warmup(warmup);
        return service;
    }
    @Test void connected_member_warms_the_notice() {
        service().warmNotice(user,company,notice);
        verify(warmup).request(user,notice);
    }
    @Test void non_member_is_rejected_and_nothing_is_warmed() {
        when(members.requireConnectedMember(user,company)).thenThrow(new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED));
        assertThrows(BusinessException.class,()->service().warmNotice(user,company,notice));
        verifyNoInteractions(warmup);
    }
    @Test void missing_ids_are_invalid() {
        assertThrows(BusinessException.class,()->service().warmNotice(user,null,notice));
        assertThrows(BusinessException.class,()->service().warmNotice(user,company,null));
        verifyNoInteractions(warmup);
    }
}
