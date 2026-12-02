package a509.sai42.conversation;

import java.util.*;
import java.util.regex.Pattern;

/** Deterministic sections over already-authorized current notice spans; no source text is invented. */
final class ChatNoticeSections {
    private static final Pattern HEADING=Pattern.compile("^(?:제\\s*\\d{1,2}\\s*조|\\d{1,2}\\s*[.)]|[Ⅰ-Ⅻ]+[.)]?|[IVX]{1,6}[.)])\\s*(?!\\d)\\S.*");
    private ChatNoticeSections() {}
    static boolean submission(String question) {
        return question.matches("(?s).*(?:서류|증빙|구비|문서).*")
            && question.matches("(?s).*(?:제출|필요|준비|목록|구비|증빙).*");
    }
    static boolean heading(String text) {
        String t=text.strip();
        return t.length()<=80 && !t.matches("(?s).*\\d+\\s*(?:부|매|개|건).*?")
            && (HEADING.matcher(t).matches() || t.matches("(?:[【\\[])?(?:제출\\s*서류|구비\\s*서류)(?:[】\\]])?"));
    }
    static List<Map<String,Object>> group(List<Map<String,Object>> spans) {
        var result=new ArrayList<Map<String,Object>>();
        var section=new ArrayList<Map<String,Object>>();String document="",title="";
        for(var span:spans) {
            String doc=Objects.toString(span.get("documentId"),"");String text=Objects.toString(span.get("text"),"");
            if(!doc.equals(document) || heading(text)) {
                flush(result,section,title);section.clear();title=heading(text)?text.strip():"";document=doc;
            }
            section.add(span);
        }
        flush(result,section,title);
        return result;
    }
    @SuppressWarnings("unchecked")
    private static void flush(List<Map<String,Object>> result,List<Map<String,Object>> section,String title) {
        if(section.isEmpty())return;
        var parts=new ArrayList<Map<String,Object>>();var text=new StringBuilder();int sequence=0;
        for(var span:section) {
            String raw=(String)span.get("text");
            for(int start=0;start<raw.length();) {
                int end=Math.min(raw.length(),start+5500);
                if(end<raw.length() && Character.isHighSurrogate(raw.charAt(end-1)))end--;
                String piece=raw.substring(start,end);
                if(text.length()+piece.length()+1>5800 || parts.size()>=128) {emit(result,parts,text,title,sequence++);parts.clear();text.setLength(0);}
                parts.add(span);if(!text.isEmpty())text.append('\n');text.append(piece);start=end;
            }
        }
        emit(result,parts,text,title,sequence);
    }
    @SuppressWarnings("unchecked")
    private static void emit(List<Map<String,Object>> result,List<Map<String,Object>> parts,StringBuilder text,String title,int sequence) {
        if(parts.isEmpty())return;
        var first=parts.getFirst();var source=new LinkedHashMap<String,Object>(first);
        var ids=parts.stream().map(p->(String)p.get("evidenceId")).distinct().toList();
        var fingerprints=parts.stream().map(p->p.get("evidenceId")+":"+p.get("version")).toList();
        String content=text.toString();
        source.put("evidenceId","notice-section:"+ChatPolicy.hash(first.get("documentId")+":"+String.join(",",ids)+":"+sequence+":"+content));
        source.put("version",ChatPolicy.hash(String.join(",",fingerprints)+":"+content));
        source.put("text",content);source.put("noticeEvidenceIds",ids);
        var location=new LinkedHashMap<String,Object>((Map<String,Object>)first.getOrDefault("location",Map.of()));
        if(!title.isBlank())location.put("sectionTitle",title);
        location.put("sectionPart",sequence+1);source.put("location",location);
        result.add(source);
    }
}
