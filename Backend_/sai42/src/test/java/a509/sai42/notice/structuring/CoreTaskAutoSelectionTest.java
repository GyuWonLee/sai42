package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.sql.ResultSet;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

class CoreTaskAutoSelectionTest {
 record Source(String title,String body,boolean evidence) {}
 final UUID revision=UUID.randomUUID(),review=UUID.randomUUID(),set=UUID.randomUUID(),selection=UUID.randomUUID();
 final NamedParameterJdbcTemplate jdbc=mock(NamedParameterJdbcTemplate.class);
 final NoticeAdoptionService adoption=mock(NoticeAdoptionService.class);
 CoreTaskAutoSelection subject=new CoreTaskAutoSelection(jdbc,adoption);

 @SuppressWarnings({"unchecked","rawtypes"})
 CoreTaskAutoSelection.Result select(Source... sources)throws Exception{
  when(jdbc.queryForList(anyString(),any(SqlParameterSource.class),eq(UUID.class))).thenReturn(List.of(set));
  when(jdbc.query(anyString(),any(SqlParameterSource.class),any(RowMapper.class))).thenAnswer(inv->{
   RowMapper mapper=inv.getArgument(2);var rows=new ArrayList<>();
   for(int i=0;i<sources.length;i++){var rs=mock(ResultSet.class);var s=sources[i];
    when(rs.getObject("id",UUID.class)).thenReturn(UUID.randomUUID());when(rs.getString("item_id")).thenReturn("task-"+i);
    when(rs.getString("requirement_type")).thenReturn("TASK");when(rs.getString("title")).thenReturn(s.title());
    when(rs.getString("description")).thenReturn(s.body());when(rs.getBoolean("has_evidence")).thenReturn(s.evidence());
    rows.add(mapper.mapRow(rs,i));
   }return rows;
  });
  when(adoption.coreTaskSelection(eq(revision),eq(review),anyString(),anyList(),eq(0),anyMap())).thenReturn(selection);
  when(adoption.equalWeightPackage(revision,selection)).thenReturn(Optional.of(UUID.randomUUID()));
  return subject.select(revision,review,set);
 }
 @SuppressWarnings({"unchecked","rawtypes"})
 List<NoticeAdoptionService.TaskItem> selectedItems(){
  ArgumentCaptor<List> captor=ArgumentCaptor.forClass(List.class);
  verify(adoption).coreTaskSelection(eq(revision),eq(review),anyString(),captor.capture(),eq(0),anyMap());
  return captor.getValue();
 }
 @Test void 서약서_서두는_원본을_보존한_제외항목이고_실제_과업만_가중치를_받는다()throws Exception{
  var result=select(new Source("청렴 서약","위 청렴계약 서약은 상호신뢰를 바탕으로 한 약속으로서 반드시 지킬 것입니다.\n서약자",true),
   new Source("보안 서약","본인은 『합성 시스템 용역』의 관련 업무를 수행함에 있어 다음사항을 준수할 것을 서약합니다.\n서약자",true),
   new Source("분석","대상 기술의 구성요소를 분석한다.",true));
  assertThat(result.coreTaskCount()).isEqualTo(1);assertThat(result.excludedCount()).isEqualTo(2);
  var items=selectedItems();assertThat(items).hasSize(3);
  assertThat(items.subList(0,2)).allSatisfy(i->{assertThat(i.disposition()).isEqualTo("EXCLUDED");assertThat(i.coreTaskKey()).isNull();assertThat(i.reason()).isEqualTo("AUTO_RULE_DECLARATION_FORM_NOT_CORE_TASK");});
  assertThat(items.get(2).disposition()).isEqualTo("ADOPTED");
 }
 @Test void 제외되는_서약의_근거가_없어도_근거있는_실제과업을_막지_않는다()throws Exception{
  assertThat(select(new Source("서약","본인은 『합성 용역』의 관련 업무를 수행함에 있어 다음사항을 준수할 것을 서약합니다.",false),new Source("개발","통합 플랫폼을 개발한다.",true)).status()).isEqualTo(CoreTaskAutoSelection.Status.SELECTED);
 }
 @Test void 기술적_보안과업과_문장_중간의_서약_언급은_제외하지_않는다()throws Exception{
  assertThat(select(new Source("보안","접근 제어를 구현하고 서약서 관리 기능을 개발한다.",true),new Source("검증","테스트에서는 위 청렴계약 서약은 상호신뢰를 바탕으로 한 약속으로서라는 문구를 검증한다.",true)).coreTaskCount()).isEqualTo(2);
 }
 @Test void 같은_표시제목이라도_전체_내용이_다르면_합치지_않고_완전히_같은_것만_근거를_합친다()throws Exception{
  var r=select(new Source("구성요소 분석","기술 A를 분석한다.",true),new Source("구성요소 분석","기술 B를 분석한다.",true),new Source("구성요소 분석","기술 A를  분석한다.",false));
  assertThat(r.coreTaskCount()).isEqualTo(2);assertThat(r.mergedCount()).isEqualTo(1);
 }
 @Test void 서약만_있으면_과업없음을_자동확정하지_않는다()throws Exception{
  assertThat(select(new Source("서약","위 청렴계약 서약은 상호신뢰를 바탕으로 한 약속으로서 반드시 지킨다.",true)).status()).isEqualTo(CoreTaskAutoSelection.Status.NO_TASK_ITEMS);
  verifyNoInteractions(adoption);
 }
 // 최소 검사(E, core-task-auto/v3, 스위치 켰을 때)
 CoreTaskAutoSelection.Result selectChecked(Source... sources)throws Exception{subject=new CoreTaskAutoSelection(jdbc,adoption,true);return select(sources);}
 @Test void 최소검사_꺼짐이면_짧은글_서식도_v2대로_채택한다()throws Exception{
  var r=select(new Source("서명","(인)",true),new Source("개발","통합 플랫폼을 개발한다.",true));
  assertThat(r.coreTaskCount()).isEqualTo(2);
  verify(adoption).coreTaskSelection(eq(revision),eq(review),eq("core-task-auto/v2"),anyList(),eq(0),anyMap());
 }
 @Test void 최소검사_짧은글과_서식조각은_사유를_남기고_제외한다()throws Exception{
  var r=selectChecked(new Source("가.","가.",true),new Source("별지","[별지 제3호 서식] 참가신청서",true),
   new Source("대표자","대표자 성명 홍길동 (인)",true),new Source("날짜","2026년   월   일 제출합니다",true),
   new Source("제출처","한국지능정보사회진흥원장 귀하",true),new Source("개발","통합 플랫폼을 개발한다.",true));
  assertThat(r.coreTaskCount()).isEqualTo(1);assertThat(r.excludedCount()).isEqualTo(5);
  var items=selectedItems();
  assertThat(items.get(0).reason()).isEqualTo(CoreTaskAutoSelection.REASON_TOO_SHORT);
  assertThat(items.subList(1,5)).allSatisfy(i->{assertThat(i.disposition()).isEqualTo("EXCLUDED");assertThat(i.reason()).isEqualTo(CoreTaskAutoSelection.REASON_FORM_PATTERN);});
  assertThat(items.get(5).disposition()).isEqualTo("ADOPTED");
  verify(adoption).coreTaskSelection(eq(revision),eq(review),eq(CoreTaskAutoSelection.POLICY_VERSION_MIN_CHECK),anyList(),eq(0),anyMap());
 }
 @Test void 최소검사_과업문장_속_서식_서명_낱말은_제외하지_않는다()throws Exception{
  var r=selectChecked(new Source("서식 관리","서식 관리 기능을 개발한다.",true),new Source("전자서명","전자서명(공동인증서) 연동을 구현한다.",true),
   new Source("생년월일","회원 생년월일 검증 로직을 구현한다.",true),new Source("별지","별지 서식 양식을 전산화한다.",true));
  assertThat(r.coreTaskCount()).isEqualTo(4);assertThat(r.excludedCount()).isZero();
 }
 @Test void 최소검사_제목만_다른_같은_본문은_합치고_근거를_모은다()throws Exception{
  var r=selectChecked(new Source("데이터 수집","AI 학습용 데이터를 수집·정제한다.",true),new Source("학습용 데이터를 수","AI 학습용  데이터를 수집·정제한다.",false),
   new Source("검증","품질을 검증한다.",true));
  assertThat(r.status()).isEqualTo(CoreTaskAutoSelection.Status.SELECTED);
  assertThat(r.coreTaskCount()).isEqualTo(2);assertThat(r.mergedCount()).isEqualTo(1);
  assertThat(selectedItems().get(1).disposition()).isEqualTo("MERGED");
 }
 @Test void 최소검사_별표_번호로_시작하는_과업문장과_사람수_인은_제외하지_않는다()throws Exception{
  var r=selectChecked(new Source("장비","별표 2에 따른 장비를 구축한다.",true),new Source("인력","투입 인력 3(인) 이상 상주",true),
   new Source("인력2","보조 인력 2 (인) 이상 상주",true),
   new Source("별표","별표 제2호 서식",true),new Source("별지","별지 제3호 서식",true));
  assertThat(r.coreTaskCount()).isEqualTo(3);assertThat(r.excludedCount()).isEqualTo(2);
  var items=selectedItems();
  // 숫자와 "(인)" 사이에 공백이 있어도 사람 수로 본다(AI 11-16 리뷰)
  assertThat(items.subList(0,3)).allSatisfy(i->assertThat(i.disposition()).isEqualTo("ADOPTED"));
  assertThat(items.subList(3,5)).allSatisfy(i->assertThat(i.reason()).isEqualTo(CoreTaskAutoSelection.REASON_FORM_PATTERN));
 }
 @Test void 최소검사_본문이_뻔한_짧은_문구면_제목까지_보고_다른_과업을_합치지_않는다()throws Exception{
  var r=selectChecked(new Source("데이터 수집","과업지시서 참조",true),new Source("시스템 구축","과업지시서 참조",true));
  assertThat(r.coreTaskCount()).isEqualTo(2);assertThat(r.mergedCount()).isZero();
 }
 @Test void 최소검사로_모두_제외되면_과업없음으로_보류한다()throws Exception{
  assertThat(selectChecked(new Source("서명","(서명)",true),new Source("제출","○○시장 귀하",true)).status()).isEqualTo(CoreTaskAutoSelection.Status.NO_TASK_ITEMS);
  verifyNoInteractions(adoption);
 }
}
