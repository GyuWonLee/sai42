package a509.sai42.conversation;

import java.util.*;
import java.time.Clock;
import java.lang.reflect.Constructor;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import a509.sai42.company.api.*;
import a509.sai42.company.document.DocumentQueryService;
import a509.sai42.notice.basic.NoticeChatQueryService;
import a509.sai42.notice.query.NoticeTimingReader;
import a509.sai42.notice.saved.SavedNoticeService;
import a509.sai42.notice.preparation.PreparationService;
import a509.sai42.recommendation.service.RecommendationListQueryService;
import tools.jackson.databind.json.JsonMapper;

/** Actual owning saved/preparation services + SQL repositories + conversation service on a fresh PostgreSQL schema. */
class ChatLookupPersistenceTest {
    ConversationPersistenceTest fixture;
    OwnedChatLookupProvider adapter;
    ChatTools tools;
    ConversationService service;
    @BeforeAll static void database() throws Exception {ConversationPersistenceTest.database();}
    static Object construct(String name,Object...args) throws Exception {
        for(Constructor<?> c:Class.forName(name).getDeclaredConstructors())if(c.getParameterCount()==args.length){c.setAccessible(true);return c.newInstance(args);}
        throw new IllegalArgumentException(name);
    }
    @BeforeEach void setup() throws Exception {
        fixture=new ConversationPersistenceTest();fixture.setup();
        when(fixture.members.findCurrentMembership(fixture.user)).thenReturn(Optional.of(new CurrentMembership(fixture.company,CompanyRole.MEMBER,ConnectionStatus.CONNECTED)));
        var jdbc=new NamedParameterJdbcTemplate(ConversationPersistenceTest.data);
        var timings=mock(NoticeTimingReader.class);when(timings.read(anyCollection())).thenReturn(Map.of());
        var saved=(SavedNoticeService)construct("a509.sai42.notice.saved.SavedNoticeService",fixture.members,
            construct("a509.sai42.notice.saved.SavedNoticeRepository",jdbc),Clock.systemUTC(),timings);
        var preparation=(PreparationService)construct("a509.sai42.notice.preparation.PreparationService",fixture.members,
            construct("a509.sai42.notice.preparation.PreparationRepository",jdbc),null,Clock.systemUTC(),timings,null);
        var beans=new StaticListableBeanFactory();beans.addBean("saved",saved);beans.addBean("preparation",preparation);
        adapter=spy(new OwnedChatLookupProvider(fixture.members,beans.getBeanProvider(RecommendationListQueryService.class),beans.getBeanProvider(SavedNoticeService.class),beans.getBeanProvider(PreparationService.class)));beans.addBean("lookup",adapter);
        tools=new ChatTools(fixture.members,mock(NoticeChatQueryService.class),mock(DocumentQueryService.class),beans.getBeanProvider(ChatLookupProvider.class));
        service=new ConversationService(ConversationPersistenceTest.db,fixture.members,fixture.sources,fixture.provider,new JsonMapper(),new DataSourceTransactionManager(ConversationPersistenceTest.data),tools,100000,500000);
    }
    UUID notice(){UUID n=ConversationPersistenceTest.insertNotice();ConversationPersistenceTest.insertRevision(n);return n;}
    UUID save(UUID user,UUID company,UUID notice) {
        UUID id=UUID.randomUUID();ConversationPersistenceTest.db.sql("INSERT INTO saved_opportunities(id,company_id,saved_by_user_id,opportunity_id,saved_at,is_active,is_test_data) VALUES(:id,:c,:u,:n,CURRENT_TIMESTAMP,true,false)")
            .param("id",id).param("c",company).param("u",user).param("n",notice).update();return id;
    }
    UUID company(){UUID id=UUID.randomUUID();ConversationPersistenceTest.db.sql("INSERT INTO companies(id,business_registration_no,company_status) VALUES(:id,:brn,'ACTIVE')")
        .param("id",id).param("brn",String.format("%010d",Math.floorMod(id.getLeastSignificantBits(),10000000000L))).update();return id;}
    @Test void real_personal_saved_query_excludes_old_company_and_other_user(){
        UUID target=notice();save(fixture.user,fixture.company,target);save(fixture.user,company(),notice());
        var other=new ConversationPersistenceTest();other.setup();save(other.user,fixture.company,notice());
        var result=adapter.lookup(fixture.user,fixture.company,ChatLookupProvider.Topic.SAVED_NOTICES);
        assertEquals(List.of(target),result.items().stream().map(ChatLookupProvider.Item::id).toList());
    }
    @Test void real_preparation_projection_is_bounded_scoped_and_read_only(){
        UUID foreign=company();
        for(int n=0;n<7;n++) {
            UUID notice=notice();UUID revision=ConversationPersistenceTest.db.sql("SELECT id FROM opportunity_revision WHERE opportunity_id=:id").param("id",notice).query(UUID.class).single();
            String status=n%3==0?"STOPPED":n%3==1?"IN_PROGRESS":"COMPLETED";
            ConversationPersistenceTest.db.sql("INSERT INTO application_checklists(id,company_id,opportunity_id,checklist_status,started_at,closed_at,is_active,readiness_status,readiness_basis_json,lock_version,current_opportunity_revision_id) VALUES(:id,:c,:n,:s,CURRENT_TIMESTAMP,CASE WHEN :s='STOPPED' THEN CURRENT_TIMESTAMP ELSE NULL END,:active,'NOT_VERIFIED','{}',0,:r)")
                .param("id",UUID.randomUUID()).param("c",n==6?foreign:fixture.company).param("n",notice).param("s",status).param("active",!status.equals("STOPPED")).param("r",revision).update();
        }
        long before=ConversationPersistenceTest.db.sql("SELECT count(*) FROM preparation_status_events").query(Long.class).single();
        var result=adapter.lookup(fixture.user,fixture.company,ChatLookupProvider.Topic.PREPARATIONS);
        assertEquals(5,result.items().size());assertTrue(result.hasMore());assertTrue(result.items().stream().allMatch(i->Set.of("IN_PROGRESS","COMPLETED","STOPPED").contains(i.preparationStatus())));
        assertEquals(before,ConversationPersistenceTest.db.sql("SELECT count(*) FROM preparation_status_events").query(Long.class).single());
    }
    @Test @SuppressWarnings("unchecked") void release_keeps_historical_answer_without_rerunning_owner_queries(){
        UUID target=notice(),save=save(fixture.user,fixture.company,target),key=UUID.randomUUID();String question="저장";
        var claim=service.claim(fixture.user,fixture.conversation,question,key);var result=service.generate(fixture.user,fixture.conversation,question,claim);
        assertTrue(((List<Map<String,Object>>)result.get("references")).stream().anyMatch(r->target.toString().equals(r.get("id"))));
        assertFalse(service.delivery(fixture.user,fixture.conversation,claim.assistant()).isEmpty());
        ConversationPersistenceTest.db.sql("UPDATE saved_opportunities SET is_active=false,released_at=CURRENT_TIMESTAMP WHERE id=:id").param("id",save).update();
        clearInvocations(adapter);
        assertEquals("AT_MESSAGE_TIME",service.delivery(fixture.user,fixture.conversation,claim.assistant()).get("lookupBasis"));
        assertFalse(service.claim(fixture.user,fixture.conversation,question,key).result().isEmpty());
        var messages=(List<Map<String,Object>>)service.detail(fixture.user,fixture.conversation).get("messages");assertEquals("AT_MESSAGE_TIME",((Map<?,?>)messages.getLast().get("result")).get("lookupBasis"));
        var rooms=(List<Map<String,Object>>)service.list(fixture.user,fixture.company,null,null,20).get("items");assertTrue(rooms.getFirst().get("lastMessagePreview").toString().startsWith("\uB2F9\uC2DC"));
        verify(adapter,never()).lookup(any(),any(),any());
    }
    @Test void followup_keeps_historical_basis_after_original_save_is_released(){
        UUID target=notice(),saved=save(fixture.user,fixture.company,target);
        var first=service.claim(fixture.user,fixture.conversation,"저장",UUID.randomUUID());service.generate(fixture.user,fixture.conversation,"저장",first);
        var next=service.claim(fixture.user,fixture.conversation,"followup",UUID.randomUUID());var result=service.generate(fixture.user,fixture.conversation,"followup",next);
        assertFalse(((List<?>)result.get("toolDependencies")).isEmpty());
        ConversationPersistenceTest.db.sql("UPDATE saved_opportunities SET is_active=false,released_at=CURRENT_TIMESTAMP WHERE id=:id").param("id",saved).update();
        assertEquals("AT_MESSAGE_TIME",service.delivery(fixture.user,fixture.conversation,next.assistant()).get("lookupBasis"));
    }
    @Test void historical_lookup_does_not_bypass_revoked_membership_or_source_access() {
        UUID target=notice();save(fixture.user,fixture.company,target);
        var claim=service.claim(fixture.user,fixture.conversation,"\uC800\uC7A5",UUID.randomUUID());service.generate(fixture.user,fixture.conversation,"\uC800\uC7A5",claim);
        assertEquals("COMPLETED",service.executionStatus(fixture.user,fixture.conversation,claim.assistant()));
        when(fixture.sources.stillAllowed(any(),any(),any())).thenReturn(false);
        assertTrue(service.delivery(fixture.user,fixture.conversation,claim.assistant()).isEmpty());
        when(fixture.members.requireConnectedMember(any(),any())).thenThrow(new a509.sai42.common.exception.BusinessException(a509.sai42.common.exception.CommonErrorCode.COMPANY_ACCESS_DENIED));
        assertThrows(a509.sai42.common.exception.BusinessException.class,()->service.detail(fixture.user,fixture.conversation));
    }

}
