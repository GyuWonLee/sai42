package a509.sai42.conversation;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import a509.sai42.company.api.*;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.notice.basic.NoticeChatQueryService;
import tools.jackson.databind.json.JsonMapper;

class ChatSourcesCurrentPolicyTest {
    @Test void excluded_or_refreshed_profile_cannot_reuse_old_sources() {
        UUID user=UUID.randomUUID(),company=UUID.randomUUID(),revision=UUID.randomUUID(),evidence=UUID.randomUUID();
        var profiles=mock(CompanyProfileQueryService.class);
        var members=mock(MembershipQueryService.class);
        var item=new ProfileItem(UUID.randomUUID(),"companySize","SME","USER_SUPPLEMENT",null,"MEMBER_CONFIRMED",List.of(evidence));
        var snapshot=new CompanyProfileSnapshot(company,DataBasis.COMPANY_SHARED,revision,1,"hash-1",Instant.now(),List.of(item),List.of());
        when(profiles.findLatestProfile(company,DataBasis.COMPANY_SHARED)).thenReturn(Optional.of(snapshot));
        when(profiles.findEvidenceAvailability(company,DataBasis.COMPANY_SHARED,revision,List.of(evidence)))
            .thenReturn(List.of(new EvidenceAvailability(evidence,EvidenceAvailability.Status.AVAILABLE,EvidenceAvailability.SourceStatus.AVAILABLE,null)));
        var sources=new ChatSources(mock(NoticeChatQueryService.class),profiles,members,new JsonMapper());
        Map<String,Object> room=Map.of("company_id",company);
        var old=sources.load(user,room);assertEquals(1,old.size());assertTrue(sources.stillAllowed(user,room,old));
        when(profiles.findEvidenceAvailability(company,DataBasis.COMPANY_SHARED,revision,List.of(evidence)))
            .thenReturn(List.of(new EvidenceAvailability(evidence,EvidenceAvailability.Status.BLOCKED,EvidenceAvailability.SourceStatus.AVAILABLE,"excluded")));
        assertTrue(sources.load(user,room).isEmpty());assertFalse(sources.stillAllowed(user,room,old));
        var refreshed=new CompanyProfileSnapshot(company,DataBasis.COMPANY_SHARED,UUID.randomUUID(),2,"hash-2",Instant.now(),List.of(),List.of());
        when(profiles.findLatestProfile(company,DataBasis.COMPANY_SHARED)).thenReturn(Optional.of(refreshed));
        assertFalse(sources.stillAllowed(user,room,old));
    }
    @Test void derived_hwpx_location_does_not_inherit_legacy_original_page() {
        UUID user=UUID.randomUUID(),company=UUID.randomUUID(),notice=UUID.randomUUID();
        var notices=mock(NoticeChatQueryService.class);var profiles=mock(CompanyProfileQueryService.class);
        when(profiles.findLatestProfile(any(),any())).thenReturn(Optional.empty());
        when(notices.evidence(user,notice)).thenReturn(List.of(Map.of("id",UUID.randomUUID(),"document_id",UUID.randomUUID(),
            "quote_text","합성 문단","content_hash","hash","original_name","source.hwp","page_no",8,
            "location","{\"locationBasis\":\"DERIVED_HWPX\",\"paragraph\":3,\"source\":\"OCR\"}")));
        var sources=new ChatSources(notices,profiles,mock(MembershipQueryService.class),new JsonMapper());
        var location=(Map<?,?>)sources.load(user,Map.of("company_id",company,"opportunity_id",notice)).getFirst().get("location");
        assertFalse(location.containsKey("page"));assertEquals("DERIVED_HWPX",location.get("locationBasis"));assertEquals("OCR",location.get("source"));
    }
}
