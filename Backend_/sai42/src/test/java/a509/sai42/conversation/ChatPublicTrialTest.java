package a509.sai42.conversation;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import a509.sai42.company.api.*;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.*;
import a509.sai42.notice.basic.NoticeChatQueryService;
import a509.sai42.company.document.DocumentQueryService;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;

class ChatPublicTrialTest {
    ConversationPersistenceTest f;
    UUID room;
    AtomicInteger calls;
    @BeforeAll static void database() throws Exception {ConversationPersistenceTest.database();}
    @BeforeEach void setup() {
        f=new ConversationPersistenceTest();f.setup();calls=new AtomicInteger();
        when(f.members.requireConnectedMember(f.user,f.company)).thenThrow(new BusinessException(CommonErrorCode.AFFILIATION_VERIFICATION_REQUIRED));
        when(f.members.requirePublicViewer(f.user,f.company)).thenReturn(new PublicViewerAccess(f.user,f.company,CompanyRole.ADMIN_CANDIDATE,DataBasis.PUBLIC_ONLY));
        when(f.provider.answerTrial(anyString(),anyString(),anyList(),anyList(),anyList(),anyLong())).thenAnswer(i->{calls.incrementAndGet();return response(70,30);});
        room=newRoom();
    }
    static Map<String,Object> response(long input,long output) {return Map.of("text","공개 자료로 확인해 주세요.","model",ChatPolicy.MODEL,"evidence",List.of(),"references",List.of(),"usage",Map.of("inputTokens",input,"outputTokens",output));}
    UUID newRoom() {return (UUID)f.service.create(f.user,f.company,"GENERAL",null).get("conversationId");}
    long budget() {return f.db.sql("SELECT reserved_units FROM ai_chat_trial_budgets WHERE user_id=:u").param("u",f.user).query(Long.class).single();}
    long attempts() {return f.db.sql("SELECT attempts FROM ai_chat_trial_budgets WHERE user_id=:u").param("u",f.user).query(Long.class).single();}
    @Test void access_is_read_only_and_tracks_reservation_settlement_and_limit() {
        var first=f.service.access(f.user,f.company,null);
        assertEquals(true,first.get("available"));assertEquals(5,first.get("remainingAttempts"));assertEquals(20000L,first.get("remainingTokens"));
        assertEquals(0L,f.db.sql("SELECT count(*) FROM ai_chat_trial_budgets WHERE user_id=:u").param("u",f.user).query(Long.class).single());
        var c=f.service.claim(f.user,room,"공개 질문",UUID.randomUUID());
        var busy=f.service.access(f.user,f.company,room);assertEquals(false,busy.get("available"));assertEquals("CHAT_TRIAL_BUSY",busy.get("blockedReason"));assertEquals(4,busy.get("remainingAttempts"));
        f.service.generate(f.user,room,"공개 질문",c);
        assertEquals(19900L,f.service.access(f.user,f.company,room).get("remainingTokens"));
        for(int i=0;i<4;i++){var next=f.service.claim(f.user,room,"질문",UUID.randomUUID());f.service.generate(f.user,room,"질문",next);}
        assertEquals("CHAT_TRIAL_EXHAUSTED",f.service.access(f.user,f.company,room).get("blockedReason"));
    }
    @Test void unknown_is_distinct_from_exhaustion_and_purged_room_cannot_be_opened() {
        var c=f.service.claim(f.user,room,"질문",UUID.randomUUID());
        when(f.provider.answerTrial(anyString(),anyString(),anyList(),anyList(),anyList(),anyLong())).thenThrow(new IllegalStateException("timeout"));
        assertThrows(BusinessException.class,()->f.service.generate(f.user,room,"질문",c));
        assertEquals("CHAT_TRIAL_USAGE_UNCERTAIN",f.service.access(f.user,f.company,room).get("blockedReason"));
        f.db.sql("UPDATE ai_conversations SET content_purged_at=CURRENT_TIMESTAMP WHERE id=:id").param("id",room).update();
        assertThrows(BusinessException.class,()->f.service.access(f.user,f.company,room));
        assertThrows(BusinessException.class,()->f.service.access(UUID.randomUUID(),f.company,null));
    }
    @Test void purge_before_send_refunds_trial_reservation_once_and_keeps_attempt() {
        var c=f.service.claim(f.user,room,"질문",UUID.randomUUID());
        var tx=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(f.data));
        var purge=new ConversationPurgeService(f.db);
        tx.executeWithoutResult(t->purge.purgeUserConversations(f.user));
        assertEquals(0,budget());assertEquals(1,attempts());assertThrows(BusinessException.class,()->f.service.generate(f.user,room,"질문",c));
        tx.executeWithoutResult(t->purge.purgeUserConversations(f.user));assertEquals(0,budget());
        assertThrows(BusinessException.class,()->f.service.detail(f.user,room));assertEquals(0,calls.get());
    }
    @Test void purge_after_send_settles_late_usage_without_resurrecting_content() throws Exception {
        var entered=new CountDownLatch(1);var gate=new CountDownLatch(1);var pool=Executors.newSingleThreadExecutor();
        when(f.provider.answerTrial(anyString(),anyString(),anyList(),anyList(),anyList(),anyLong())).thenAnswer(i->{entered.countDown();assertTrue(gate.await(10,TimeUnit.SECONDS));return response(70,30);});
        var c=f.service.claim(f.user,room,"질문",UUID.randomUUID());
        try {
            var job=pool.submit(()->{try {f.service.generate(f.user,room,"질문",c);}catch(BusinessException purged){}});
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            var tx=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(f.data));
            tx.executeWithoutResult(t->new ConversationPurgeService(f.db).purgeCompanyConversations(f.company));
            assertEquals(20000,budget());gate.countDown();job.get(10,TimeUnit.SECONDS);
            assertEquals(100,budget());assertEquals(1,attempts());
            assertEquals("",f.db.sql("SELECT body_text FROM ai_messages WHERE id=:id").param("id",c.assistant()).query(String.class).single());
            assertThrows(BusinessException.class,()->f.service.detail(f.user,room));
        } finally {gate.countDown();pool.shutdownNow();}
    }
    @Test void candidate_gets_public_room_and_shared_history_stays_hidden() {
        assertEquals("PUBLIC_ONLY",f.service.detail(f.user,room).get("dataBasis"));
        assertEquals(CommonErrorCode.RESOURCE_NOT_FOUND,assertThrows(BusinessException.class,()->f.service.detail(f.user,f.conversation)).getErrorCode());
        var items=(List<Map<String,Object>>)f.service.list(f.user,f.company,null,null,20).get("items");
        assertEquals(List.of(room),items.stream().map(i->i.get("conversationId")).toList());
        assertThrows(BusinessException.class,()->f.service.detail(UUID.randomUUID(),room));
    }
    @Test void five_calls_across_rooms_are_lifetime_and_replay_is_free() {
        for(int n=0;n<5;n++) {
            UUID current=n==0?room:newRoom(),key=UUID.randomUUID();
            var claim=f.service.claim(f.user,current,"공개 질문",key);f.service.generate(f.user,current,"공개 질문",claim);
            assertFalse(f.service.claim(f.user,current,"공개 질문",key).created());
        }
        assertEquals(5,attempts());assertEquals(500,budget());assertEquals(5,calls.get());
        assertEquals(ChatErrorCode.CHAT_TRIAL_EXHAUSTED,assertThrows(BusinessException.class,()->f.newService(100000,500000).claim(f.user,newRoom(),"여섯 번째",UUID.randomUUID())).getErrorCode());
    }
    @Test void token_limit_is_cumulative_and_unknown_does_not_reopen_budget() {
        when(f.provider.answerTrial(anyString(),anyString(),anyList(),anyList(),anyList(),anyLong())).thenThrow(new IllegalStateException("timeout"));
        var c=f.service.claim(f.user,room,"공개 질문",UUID.randomUUID());
        assertThrows(BusinessException.class,()->f.service.generate(f.user,room,"공개 질문",c));
        assertEquals("UNKNOWN",f.service.executionStatus(f.user,room,c.assistant()));assertEquals(20000,budget());
        assertThrows(BusinessException.class,()->f.service.claim(f.user,newRoom(),"다른 질문",UUID.randomUUID()));
        assertEquals(1,attempts());
    }
    @Test void actual_usage_releases_only_unused_tokens_and_never_overruns() {
        when(f.provider.answerTrial(anyString(),anyString(),anyList(),anyList(),anyList(),anyLong())).thenReturn(response(18000,1000));
        var c=f.service.claim(f.user,room,"공개 질문",UUID.randomUUID());f.service.generate(f.user,room,"공개 질문",c);
        assertEquals(19000,budget());assertThrows(BusinessException.class,()->f.service.claim(f.user,newRoom(),"질문",UUID.randomUUID()));
        assertEquals(1,attempts());
    }
    @Test void missing_or_overreported_usage_does_not_publish_or_release() {
        when(f.provider.answerTrial(anyString(),anyString(),anyList(),anyList(),anyList(),anyLong())).thenReturn(response(20000,1));
        var c=f.service.claim(f.user,room,"공개 질문",UUID.randomUUID());assertThrows(BusinessException.class,()->f.service.generate(f.user,room,"공개 질문",c));
        assertTrue(f.service.delivery(f.user,room,c.assistant()).isEmpty());assertEquals(20000,budget());
    }
    @Test void simultaneous_rooms_cannot_double_reserve_the_user_budget() throws Exception {
        UUID other=newRoom();var pool=Executors.newFixedThreadPool(2);var start=new CountDownLatch(1);
        try {
            var jobs=new ArrayList<Future<Boolean>>();
            for(UUID id:List.of(room,other))jobs.add(pool.submit(()->{start.await();try {f.service.claim(f.user,id,"동시 질문",UUID.randomUUID());return true;}catch(BusinessException denied){return false;}}));
            start.countDown();int accepted=0;for(var job:jobs)if(job.get(10,TimeUnit.SECONDS))accepted++;
            assertEquals(1,accepted);assertEquals(1,attempts());assertEquals(20000,budget());
        } finally {pool.shutdownNow();}
    }
    @Test void cancel_before_dispatch_refunds_tokens_but_not_attempt() {
        UUID key=UUID.randomUUID();var c=f.service.claim(f.user,room,"공개 질문",key);f.service.cancel(f.user,room,key);
        assertTrue(f.service.generate(f.user,room,"공개 질문",c).isEmpty());assertEquals(0,budget());assertEquals(1,attempts());assertEquals(0,calls.get());
        assertFalse(f.service.claim(f.user,room,"공개 질문",key).created());
    }
    @Test void promotion_never_upgrades_public_room_or_skips_trial_quota() {
        doReturn(new CompanyAccess(f.user,f.company,CompanyRole.MEMBER)).when(f.members).requireConnectedMember(f.user,f.company);
        assertEquals("PUBLIC_ONLY",f.service.detail(f.user,room).get("dataBasis"));
        var c=f.service.claim(f.user,room,"공개 질문",UUID.randomUUID());f.service.generate(f.user,room,"공개 질문",c);
        assertEquals(1,calls.get());assertEquals(1,attempts());
        assertEquals("COMPANY_SHARED",f.service.detail(f.user,newRoom()).get("dataBasis"));
    }
    @Test void public_sources_and_tools_never_read_company_services() {
        var profiles=mock(CompanyProfileQueryService.class);var notices=mock(NoticeChatQueryService.class);var documents=mock(DocumentQueryService.class);
        Map<String,Object> publicRoom=Map.of("company_id",f.company,"chat_data_basis","PUBLIC_ONLY");
        var sources=new ChatSources(notices,profiles,f.members,new JsonMapper());assertTrue(sources.load(f.user,publicRoom).isEmpty());verifyNoInteractions(profiles);
        var lookups=mock(ObjectProvider.class);var tools=new ChatTools(f.members,notices,documents,lookups);
        assertTrue(tools.lookupPublic(f.user,f.company,"기업 문서 준비 추천 저장").isEmpty());verifyNoInteractions(documents,lookups);
    }
    @Test void membership_revocation_blocks_recovery_before_provider() {
        when(f.members.requirePublicViewer(f.user,f.company)).thenThrow(new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED));
        assertThrows(BusinessException.class,()->f.service.claim(f.user,room,"공개 질문",UUID.randomUUID()));assertEquals(0,calls.get());
    }
    @Test void missing_usage_is_not_accepted_as_zero_cost() {
        when(f.provider.answerTrial(anyString(),anyString(),anyList(),anyList(),anyList(),anyLong())).thenReturn(Map.of("text","answer","model",ChatPolicy.MODEL));
        var c=f.service.claim(f.user,room,"공개 질문",UUID.randomUUID());assertThrows(BusinessException.class,()->f.service.generate(f.user,room,"공개 질문",c));
        assertTrue(f.service.delivery(f.user,room,c.assistant()).isEmpty());assertEquals(20000,budget());
    }
    @Test void public_room_has_no_information_writes_even_after_promotion() {
        var profiles=mock(CompanyProfileQueryService.class);var items=mock(a509.sai42.company.profile.supplement.ProfileItemService.class);
        var documents=mock(DocumentQueryService.class);var status=mock(ChatDocumentStatus.class);var outbox=mock(a509.sai42.company.outbox.CompanyOutboxWriter.class);
        var information=new ChatInformationService(f.db,f.members,profiles,items,documents,new JsonMapper(),status,outbox);
        assertTrue(information.list(f.user,room).isEmpty());assertTrue(information.ensure(f.user,room,UUID.randomUUID(),"참여 자격 정보").isEmpty());
        doReturn(new CompanyAccess(f.user,f.company,CompanyRole.MEMBER)).when(f.members).requireConnectedMember(f.user,f.company);
        assertThrows(BusinessException.class,()->information.respond(f.user,room,UUID.randomUUID(),null));
        verifyNoInteractions(profiles,items,documents,status,outbox);
    }
    @Test void cancellation_after_dispatch_settles_known_usage_and_blocks_late_publish() throws Exception {
        var entered=new CountDownLatch(1);var gate=new CountDownLatch(1);var pool=Executors.newSingleThreadExecutor();
        when(f.provider.answerTrial(anyString(),anyString(),anyList(),anyList(),anyList(),anyLong())).thenAnswer(i->{entered.countDown();assertTrue(gate.await(8,TimeUnit.SECONDS));return response(70,30);});
        UUID key=UUID.randomUUID();var c=f.service.claim(f.user,room,"공개 질문",key);
        try {
            var job=pool.submit(()->{try {f.service.generate(f.user,room,"공개 질문",c);}catch(BusinessException cancelled) {}});
            assertTrue(entered.await(5,TimeUnit.SECONDS));f.service.cancel(f.user,room,key);gate.countDown();job.get(10,TimeUnit.SECONDS);
            assertEquals("UNKNOWN",f.service.executionStatus(f.user,room,c.assistant()));assertEquals(100,budget());assertTrue(f.service.delivery(f.user,room,c.assistant()).isEmpty());
        } finally {gate.countDown();pool.shutdownNow();}
    }

    @Test void company_reference_from_provider_is_not_published_in_trial() {
        var result=new LinkedHashMap<String,Object>(response(70,30));result.put("references",List.of(Map.of("type","SCREEN","route","COMPANY_PROFILE")));
        when(f.provider.answerTrial(anyString(),anyString(),anyList(),anyList(),anyList(),anyLong())).thenReturn(result);
        var c=f.service.claim(f.user,room,"공개 질문",UUID.randomUUID());assertThrows(BusinessException.class,()->f.service.generate(f.user,room,"공개 질문",c));
        assertTrue(f.service.delivery(f.user,room,c.assistant()).isEmpty());
    }

}
