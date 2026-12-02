package a509.sai42.conversation;

import java.util.*;
import org.springframework.stereotype.Service;
import a509.sai42.notice.basic.NoticeChatQueryService;
import a509.sai42.company.api.*;
import a509.sai42.common.domain.DataBasis;
import tools.jackson.databind.json.JsonMapper;

@Service
public class ChatSources {
    private final NoticeChatQueryService notices;
    private final CompanyProfileQueryService profiles;
    private final MembershipQueryService membership;
    private final JsonMapper json;
    private ChatDocumentRetrieval documentRetrieval;
    private ChatCompanyContext companyContext;
    private static final Set<String> FIELDS=Set.of("companyName","companySize","annualRevenue","employeeCount","licenses","certifications","procurementRegistration","industryCodes");
    public ChatSources(NoticeChatQueryService notices, CompanyProfileQueryService profiles, MembershipQueryService membership, JsonMapper json) {
        this.notices=notices;this.profiles=profiles;this.membership=membership;this.json=json;
    }
    @org.springframework.beans.factory.annotation.Autowired
    public ChatSources(NoticeChatQueryService notices, CompanyProfileQueryService profiles, MembershipQueryService membership,
            JsonMapper json,ChatDocumentRetrieval documentRetrieval, ChatCompanyContext companyContext) {
        this(notices,profiles,membership,json);this.documentRetrieval=documentRetrieval;this.companyContext=companyContext;
    }
    public ChatSources(NoticeChatQueryService notices, CompanyProfileQueryService profiles, MembershipQueryService membership,
            JsonMapper json, ChatDocumentRetrieval documentRetrieval) {
        this(notices,profiles,membership,json);this.documentRetrieval=documentRetrieval;
    }
    public List<Map<String,Object>> searchDocuments(UUID user,Map<String,Object> conversation,String question) {
        ChatAccess.require(membership,user,conversation);
        return documentRetrieval==null?List.of():documentRetrieval.search(user,conversation,question);
    }
    public void notice(UUID user, UUID notice) { notices.latest(user,notice); }
    public UUID noticeRevision(UUID user,UUID notice) {return (UUID)notices.latest(user,notice).get("id");}
    @SuppressWarnings("unchecked")
    public List<Map<String,Object>> load(UUID user, Map<String,Object> conversation) {
        UUID company=(UUID)conversation.get("company_id");
        ChatAccess.require(membership,user,conversation);
        List<Map<String,Object>> sources=new ArrayList<>();
        if(conversation.get("opportunity_id") instanceof UUID notice)sources.addAll(noticeSections(user,notice));
        if(ChatAccess.trial(conversation))return sources;
        // GENERAL uses current profile as read-only tool summary, never notice quotations.
        profiles.findLatestProfile(company,DataBasis.COMPANY_SHARED).ifPresent(p -> {
            for(var item:p.items()) {
                if(!FIELDS.contains(item.field()) || item.resolutionStatus()!=ProfileItem.ResolutionStatus.RESOLVED || item.evidenceIds().isEmpty()) continue;
                var available=profiles.findEvidenceAvailability(company,DataBasis.COMPANY_SHARED,p.revisionId(),item.evidenceIds());
                if(available.size()!=item.evidenceIds().size() || available.stream().anyMatch(e->e.status()!=EvidenceAvailability.Status.AVAILABLE)) continue;
                String text=json.writeValueAsString(Map.of("field",item.field(),"scope",item.scope(),"value",item.value()));
                if(text.length()>6000 || ChatPolicy.SECRET.matcher(text).find()) continue;
                sources.add(Map.of("evidenceId","profile:"+item.itemId(),"documentId",p.revisionId().toString(),
                    "version",p.profileHash(),"text",text,"sourceType","COMPANY_PROFILE","title",item.field(),"location",Map.of(),
                    "revisionEvidenceIds",item.evidenceIds().stream().map(UUID::toString).toList()));
            }
        });
        if(companyContext!=null)sources.addAll(companyContext.load(user,conversation));
        return sources;
    }
    /** Complete notice sections exactly as chat sends them (company independent). Shared by load() and the warm-up. */
    public List<Map<String,Object>> noticeSections(UUID user,UUID notice) {
        return ChatNoticeSections.group(rawNotice(user,Map.of("opportunity_id",notice)));
    }
    private List<Map<String,Object>> rawNotice(UUID user,Map<String,Object> conversation) {
        var sources=new ArrayList<Map<String,Object>>();
        if (conversation.get("opportunity_id")!=null) {
            for(var e:notices.evidence(user,(UUID)conversation.get("opportunity_id"))) {
                String text=(String)e.get("quote_text");
                String title=Objects.toString(e.get("original_name"),"");
                if(title.length()>200 || ChatPolicy.SECRET.matcher(text).find() || ChatPolicy.SECRET.matcher(title).find()) continue;
                String rawLocation=Objects.toString(e.get("location"),"{}");
                Map<String,Object> location=new LinkedHashMap<>();
                if(rawLocation.length()<=4000 && !java.util.regex.Pattern.compile("(?i)(password|api[_-]?key|secret|token|signature|downloadUrl|signedUrl|X-Amz)").matcher(rawLocation).find())location.putAll(json.readValue(rawLocation,Map.class));
                // Legacy page_no must never become an original HWP page for derived coordinates.
                if(e.get("page_no")!=null && !"DERIVED_HWPX".equals(location.get("locationBasis")))location.putIfAbsent("page",e.get("page_no"));
                sources.add(Map.of("evidenceId",e.get("id").toString(),"documentId",e.get("document_id").toString(),
                    "version",e.get("content_hash"),"text",text,"sourceType","NOTICE_DOCUMENT","title",e.get("original_name"),
                    "location",location));
            }
        }
        return sources;
    }
    public List<Map<String,Object>> noticeCitationParts(UUID user,Map<String,Object> room,Map<String,Object> source) {
        ChatAccess.require(membership,user,room);
        if(!(room.get("opportunity_id") instanceof UUID notice) || !(source.get("noticeEvidenceIds") instanceof List<?> ids))throw new IllegalArgumentException("NOTICE_CONTEXT_INVALID");
        var rows=notices.evidence(user,notice);
        var selected=rows.stream().filter(row->ids.contains(row.get("id").toString())).toList();
        if(selected.size()!=new HashSet<>(ids).size())throw new IllegalArgumentException("NOTICE_CONTEXT_WITHDRAWN");
        return selected;
    }
    public boolean stillAllowed(UUID user, Map<String,Object> conversation, List<Map<String,Object>> previous) {
        var now=new ArrayList<>(load(user,conversation));
        if(previous.stream().anyMatch(s->"NOTICE_DOCUMENT".equals(s.get("sourceType")) && !s.containsKey("noticeEvidenceIds")))now.addAll(rawNotice(user,conversation));
        var documents=previous.stream().filter(s->"COMPANY_DOCUMENT".equals(s.get("sourceType"))).toList();
        return (documents.isEmpty() || documentRetrieval!=null && documentRetrieval.stillAllowed(user,conversation,documents))
            && previous.stream().filter(s->!"COMPANY_DOCUMENT".equals(s.get("sourceType"))).allMatch(old->now.stream().anyMatch(n->ChatContextIdentity.same(old,n,json)));
    }
}
