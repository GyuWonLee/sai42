package a509.sai42.conversation;
import java.util.*;
import java.util.stream.Collectors;
/** Small BM25 baseline over the already authorized candidate set; no global index. */
final class ChatRetrieval {
    private static final Map<String,List<String>> FIELD_ALIASES=Map.of(
        "companyName",List.of("기업명","회사명","상호"),"companySize",List.of("기업 규모","중소기업"),
        "annualRevenue",List.of("매출"),"employeeCount",List.of("직원","인원","종업원"),"licenses",List.of("면허"),
        "certifications",List.of("인증"),"procurementRegistration",List.of("조달 등록","나라장터 등록"),"industryCodes",List.of("업종","분야"));
    private static List<String> tokens(String value) {return Arrays.stream(value.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+" )).filter(s->!s.isBlank()).toList();}
    private static int priority(Map<String,Object> source) {
        String id=Objects.toString(source.get("evidenceId"),"");
        // Status context must survive a crowded notice corpus; it constrains every claim.
        return id.startsWith("analysis-summary:") || id.startsWith("performance-summary:") ? 0 : 1;
    }
    static List<Map<String,Object>> rank(String question,List<Map<String,Object>> candidates) {
        if(candidates.isEmpty())return List.of();
        var corpus=candidates.stream().map(c->tokens((String)c.get("text"))).toList();
        double average=Math.max(1,corpus.stream().mapToInt(List::size).average().orElse(1));
        var query=new HashSet<>(tokens(question));Map<Map<String,Object>,Double> scores=new IdentityHashMap<>();
        boolean comparePerformance=List.of("실적","관련","경험","이력","수행","과제").stream().anyMatch(question::contains);
        var performanceQuery=new HashSet<>(query);
        if(comparePerformance)candidates.stream().filter(c->"NOTICE_DOCUMENT".equals(c.get("sourceType")))
            .forEach(c->performanceQuery.addAll(tokens(Objects.toString(c.get("text"),""))));
        for(int i=0;i<candidates.size();i++) {
            var doc=corpus.get(i);double score=0;
            boolean performance=Objects.toString(candidates.get(i).get("evidenceId"),"").startsWith("performance-record:");
            for(String term:performance?performanceQuery:query) {
                long frequency=doc.stream().filter(term::equals).count();
                long df=corpus.stream().filter(d->d.contains(term)).count();
                double idf=Math.log(1+(candidates.size()-df+0.5)/(df+0.5));
                score+=idf*(frequency*2.2)/(frequency+1.2*(0.25+0.75*doc.size()/average));
            }
            String field=Objects.toString(candidates.get(i).get("title"),"");
            if("COMPANY_PROFILE".equals(candidates.get(i).get("sourceType")) && FIELD_ALIASES.getOrDefault(field,List.of()).stream().anyMatch(question::contains))score+=100;
            scores.put(candidates.get(i),score);
        }
        var ranked=candidates.stream().sorted(Comparator.comparingInt(ChatRetrieval::priority).thenComparing(Comparator.comparingDouble((Map<String,Object> c)->scores.get(c)).reversed())).collect(Collectors.toList());
        if(ranked.stream().anyMatch(c->priority(c)==0)) {
            var notice=ranked.stream().filter(c->"NOTICE_DOCUMENT".equals(c.get("sourceType"))).findFirst();
            notice.ifPresent(n->{ranked.remove(n);int at=0;while(at<ranked.size() && priority(ranked.get(at))==0)at++;ranked.add(at,n);});
        }
        // Reserve record context for comparison; internal summaries alone cannot support it.
        if(comparePerformance) {
            var records=ranked.stream().filter(c->Objects.toString(c.get("evidenceId"),"").startsWith("performance-record:")).limit(2).toList();
            ranked.removeAll(records);
            int at=0;while(at<ranked.size() && priority(ranked.get(at))==0)at++;
            if(at<ranked.size() && "NOTICE_DOCUMENT".equals(ranked.get(at).get("sourceType")))at++;
            ranked.addAll(at,records);
        }
        return ranked;
    }
}
