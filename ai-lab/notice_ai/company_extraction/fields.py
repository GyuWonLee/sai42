"""Local field set company-fields-local-0.1 and its mapping onto what BE1 has published.

First written against 8b67fa5 (ProfileFields 2026-11-01.v3). Re-checked against backend fd2fefb (task 130, fixed
copy of task 129): ProfileFields.java VERSION 2026-11-02.v4 (only patents / patentCandidates changed),
PerformanceRecord / ProfileItem (unchanged), the new direct-supplement shapes in SupplementFields.java and
ProfileFinalizer.memberProject, API 6.11 item format table / 6.13 / 9.3, ERD 069/075/077/078/089. 6.11 shapes are
the member's direct input (USER_SUPPLEMENT); the shape a 6.13 document confirmation writes is not specified, so a
6.11 key named below is the nearest existing slot, not an agreed document mapping. Field names below are this module's draft
namespace, not team-agreed BE1 keys. Task 188 re-checks backend 8c37629 / v5: patent changes are outside
this module, member projects now accept shareRate and projectType, and NTIS has series/amount composition.
These additions do not change the extraction prompt or authorize a document-confirmation mapping. ``be1`` says where a confirmed value would go; ``be1Status`` says whether that
target exists in BE1 code/ERD (``CONFIRMED_TARGET``) or is this module's proposal (``LOCAL_PROPOSAL``) or open
(``NEEDS_BE1_DECISION``).

Labels: a value is checked against the label words around its cited block (the block itself, the previous block,
and for table cells the row's first cell and the column's header cell). ``labels`` support the field, ``conflicts``
contradict it (an issue-date label around a validUntil value). The words are a small fixed list for the synthetic
and public samples seen so far, not a measured lexicon.
"""

TEXT, DATE, AMOUNT, RATE, ENUM, IDENT = "TEXT", "DATE", "AMOUNT", "RATE", "ENUM", "IDENT"

PERFORMANCE_STATUS = ("CONTRACTED", "IN_PROGRESS", "COMPLETED")
PARTY_ROLE = ("SOLE", "JOINT_LEAD", "JOINT_MEMBER", "SUBCONTRACTOR")
DOCUMENT_KIND = ("CONTRACT", "PERFORMANCE_CERTIFICATE", "CERTIFICATE", "OTHER", "UNKNOWN")

# Words the cue text of an ENUM value must contain. A COMPLETED status needs a completion word in the source,
# never a past end date.
ENUM_CUES = {
    "performanceStatus": {
        "CONTRACTED": ("계약", "체결"),
        "IN_PROGRESS": ("수행중", "수행 중", "진행중", "진행 중", "이행중", "이행 중"),
        "COMPLETED": ("준공", "완료", "완수", "이행완료", "검수"),
    },
    "partyRole": {
        "SOLE": ("단독",),
        "JOINT_LEAD": ("대표사", "주관사", "대표"),
        "JOINT_MEMBER": ("구성원", "공동수급", "공동이행", "분담이행"),
        "SUBCONTRACTOR": ("하도급", "하수급"),
    },
}

PROJECT_FIELDS = {
    "projectName": {"kind": TEXT, "labels": ("사업명", "용역명", "계약건명", "건명", "과업명", "계약명", "사업"),
                    "conflicts": (), "be1": "PerformanceRecord.title / 089 project_name (6.11 project value.title)",
                    "be1Status": "CONFIRMED_TARGET"},
    "client": {"kind": TEXT, "labels": ("발주", "수요기관", "계약담당", "주관기관", "전문기관", "발주처", "기관"),
               "conflicts": ("계약상대자", "수급인", "수행사"),
               "be1": "PerformanceRecord.agencyName / 089 client_name (6.11 project value.client)",
               "be1Status": "CONFIRMED_TARGET"},
    "contractorName": {"kind": TEXT, "labels": ("계약상대자", "수급인", "수행사", "업체명", "상호", "계약자"),
                       "conflicts": ("발주",), "be1": "(company match check; not stored as a field)",
                       "be1Status": "LOCAL_PROPOSAL"},
    "contractDate": {"kind": DATE, "labels": ("계약일", "계약체결일", "계약 체결", "체결일"),
                     "conflicts": ("준공", "완료일", "만료"), "be1": "089 contract_date",
                     "be1Status": "CONFIRMED_TARGET"},
    "periodStart": {"kind": DATE, "labels": ("기간", "착수", "시작", "개시", "부터"),
                    "conflicts": ("발급", "발행", "만료"),
                    "be1": "PerformanceRecord.startDate / 089 start_date (6.11 project value.periodStart)",
                    "be1Status": "CONFIRMED_TARGET"},
    "periodEnd": {"kind": DATE, "labels": ("기간", "준공", "완료", "종료", "까지"),
                  "conflicts": ("발급", "발행", "착수일"),
                  "be1": "PerformanceRecord.endDate / 089 end_date (6.11 project value.periodEnd)",
                  "be1Status": "CONFIRMED_TARGET"},
    "totalAmount": {"kind": AMOUNT, "labels": ("계약금액", "총액", "총 계약", "계약액", "사업비", "도급액", "금액"),
                    "conflicts": ("지분", "분담", "당사", "자사", "귀속", "인정금액"),
                    "be1": "089 total_amount; PerformanceRecord.amount with amountScope=TOTAL_CONTRACT",
                    "be1Status": "CONFIRMED_TARGET"},
    "shareAmount": {"kind": AMOUNT, "labels": ("지분", "분담", "당사", "자사", "귀속", "실적인정", "참여금액"),
                    "conflicts": ("계약금액", "총액", "총 계약", "사업비", "도급액"),
                    "be1": "PerformanceRecord.amount with amountScope=COMPANY_SHARE, amountBasis=SOURCE_STATED. "
                           "6.11 project keeps one amount + amountScope per record; which amount a document record "
                           "with both total and share keeps (089 contract_amount vs total_amount) is open",
                    "be1Status": "NEEDS_BE1_DECISION"},
    "shareRate": {"kind": RATE, "labels": ("지분율", "지분", "참여비율", "분담비율", "비율"), "conflicts": (),
                  "be1": "069 share_rate / PerformanceRecord.shareRate (0~100, 6 decimals); verification by BE1 "
                         "before any computed amount. v5 6.11 project value.shareRate is optional (0~100, 6 decimals), passed through as UNVERIFIED; never used here to compute money",
                  "be1Status": "CONFIRMED_TARGET"},
    "partyRole": {"kind": ENUM, "values": PARTY_ROLE, "labels": (), "conflicts": (),
                  "be1": "069 party_role / PerformanceRecord.PartyRole (same 4 values; 6.11 project value.partyRole)",
                  "be1Status": "CONFIRMED_TARGET"},
    "performanceStatus": {"kind": ENUM, "values": PERFORMANCE_STATUS, "labels": (), "conflicts": (),
                          "be1": "BE1 CandidateValues: COMPLETED -> completionStatus=COMPLETED; "
                                 "IN_PROGRESS -> IN_PROGRESS; CONTRACTED/missing -> omitted (null). "
                                 "Only through user confirmation; preserve verificationStatus, never auto-adopt AI_DRAFT",
                          "be1Status": "CONFIRMED_TARGET"},
}

CERTIFICATION_FIELDS = {
    "certificationName": {"kind": TEXT, "labels": ("인증", "확인서", "등록증", "인증서", "인증명", "ISO", "인증규격"),
                          "conflicts": (),
                          "be1": "no name key in the 6.11 certifications shape; scope.certType is a code and no "
                                 "name -> certType table exists (certType is never produced here)",
                          "be1Status": "NEEDS_BE1_DECISION"},
    "certificationNo": {"kind": IDENT, "labels": ("번호", "No", "NO", "제", "호", "인증번호", "등록번호"),
                        "conflicts": ("사업자등록번호", "법인등록번호", "전화", "팩스"),
                        "be1": "certifications scope.certNo (6.11: {certType, certNo?}; without a number BE1 adds "
                               "itemKey)", "be1Status": "CONFIRMED_TARGET"},
    "issuer": {"kind": TEXT, "labels": ("발급기관", "인증기관", "발행기관", "기관", "원장", "청장", "협회"),
               "conflicts": (), "be1": "certifications value (free object in 6.11; no issuer key)",
               "be1Status": "NEEDS_BE1_DECISION"},
    "holderName": {"kind": TEXT, "labels": ("업체명", "상호", "기업명", "회사명", "인증대상", "신청인", "보유"),
                   "conflicts": ("대표자", "성명"), "be1": "(company match check; not stored as a field)",
                   "be1Status": "LOCAL_PROPOSAL"},
    "issueDate": {"kind": DATE, "labels": ("발급일", "발행일", "인증일", "발급", "등록일", "최초"),
                  "conflicts": ("유효", "만료", "까지"),
                  "be1": "ProfileItem.effectiveDate candidate (meaning of effectiveDate for certificates to confirm; "
                         "no issueDate key in 6.11)",
                  "be1Status": "NEEDS_BE1_DECISION"},
    "validFrom": {"kind": DATE, "labels": ("유효기간", "유효", "부터", "개시"), "conflicts": ("발급일", "발행일"),
                  "be1": "certifications value.validFrom (6.11 / SupplementFields.validity, optional YYYY-MM-DD); "
                         "6.13 document path to confirm", "be1Status": "CONFIRMED_TARGET"},
    "validUntil": {"kind": DATE, "labels": ("유효기간", "유효", "만료", "까지"), "conflicts": ("발급일", "발행일", "인증일"),
                   "be1": "certifications value.validUntil (6.11 / SupplementFields.validity, optional YYYY-MM-DD); "
                          "6.13 document path to confirm", "be1Status": "CONFIRMED_TARGET"},
}

FIELDS = {"PROJECT": PROJECT_FIELDS, "CERTIFICATION": CERTIFICATION_FIELDS}

# Opt-in extension; the existing field set and prompt stay byte-identical.
EXTENDED_FIELD_SET = "company-fields-local-0.2"
EXTENDED_PROMPT = "company-extract-ko-0.4-completion-validity1"
EXTENDED_POLICY = "company-structured-ko-1.1"
EXTENDED_CHECKS = "company-checks-completion-validity1"
EXTENDED_FIELDS = {
    "PROJECT": {**PROJECT_FIELDS,
        "contractDate": {**PROJECT_FIELDS["contractDate"],
            "be1": "PerformanceRecord.contractDate; actual contract date only, never award date",
            "be1Status": "CONFIRMED_TARGET"},
        "performanceStatus": {**PROJECT_FIELDS["performanceStatus"],
            "be1": "BE1 221 completionStatus: IN_PROGRESS -> IN_PROGRESS, COMPLETED -> COMPLETED; "
                   "CONTRACTED -> null. AI_DRAFT is never verified completion; retain verificationStatus",
            "be1Status": "CONFIRMED_TARGET"},
        "completedDate": {
        "kind": DATE, "labels": ("실제 완료일", "실제 준공일", "준공일", "완료일", "완수일"),
        "conflicts": ("예정", "기간", "계약일", "착수", "발급", "낙찰"),
        "be1": "PerformanceRecord.completedDate; only with COMPLETED and existing verificationStatus",
        "be1Status": "CONFIRMED_TARGET"}},
    "CERTIFICATION": {**CERTIFICATION_FIELDS, "noExpiry": {
        "kind": "EXPLICIT_NO_EXPIRY", "labels": ("유효기간", "만료", "유효"), "conflicts": (),
        "be1": "certifications value.noExpiry=true; omitted when unknown; never implies validFrom",
        "be1Status": "CONFIRMED_TARGET"}},
}
NO_EXPIRY_CUES = ("무기한", "유효기간 없음", "유효기간 제한 없음", "만료일 없음")

# A candidate without any of these is not a usable record (a lone amount is not a project).
KEY_FIELDS = {"PROJECT": ("projectName",), "CERTIFICATION": ("certificationName", "certificationNo")}
CANDIDATE_TYPES = tuple(FIELDS)
# Which BE1 075 document_type values are handled, and the types they may hold. PORTFOLIO / FINANCIAL / OTHER are
# out of scope for this version (financial ratios, staff, personal data are not extracted).
DOCUMENT_TYPES = {"PROJECT_EVIDENCE": ("PROJECT",), "CERTIFICATE": ("CERTIFICATION",)}


# Accepted BE1 ProfileFields.VERSION values (same order as BE1_PROFILE_FIELDS_VERSIONS). The version is echoed in
# result.versions (so resultContentSha256 differs per version) but is not part of the GMS request: requestSha256,
# candidates and values are the same under all accepted versions.
PROFILE_FIELDS_VERSIONS = (
    {"version": "2026-11-05.v6", "status": "CURRENT", "source": "backend 5cca06ab ProfileFields.java:35",
     "changeForThisModule": "none: v6 changes employeeCount source selection; PROJECT / CERTIFICATION targets unchanged"},
    {"version": "2026-11-04.v5", "status": "ACCEPTED_PREVIOUS", "source": "backend 8c37629 ProfileFields.java:31",
     "changeForThisModule": "same draft PROJECT / CERTIFICATION format; KIPRIS registered patents and retired "
                            "patentCandidates are outside extraction. Member project shareRate/projectType and NTIS "
                            "series do not authorize automatic mapping or extra fields"},
    {"version": "2026-11-02.v4", "status": "ACCEPTED_PREVIOUS", "source": "backend fd2fefb ProfileFields.java:27",
     "changeForThisModule": "none: v4 splits patents (empty scope = member-confirmed KIPRIS, {itemKey} = member input) "
                            "and adds patentCandidates; patents are not extracted here"},
    {"version": "2026-11-01.v3", "status": "ACCEPTED_PREVIOUS", "source": "backend 8b67fa5 ProfileFields.java",
     "changeForThisModule": "same PROJECT / CERTIFICATION targets as v4; kept for requests pinned before v4. Drop "
                            "when BE1 changes a target used here or stops sending v3"},
)

# BE1 keys a confirmed value could belong to that this module deliberately does not fill.
NOT_PRODUCED_BE1_KEYS = (
    {"be1Key": "certifications scope.certType", "reason": "code (6.11 list, e.g. ISO_27001) needs a certificate "
     "name -> code table that BE1 has not published; the user or BE1 sets it at confirmation"},
    {"be1Key": "patents / patentCandidates", "reason": "v5 empty-scope patents are KIPRIS registered patents without member confirmation; "
     "patentCandidates is retired (historical v4 only). Member-input patents keep itemKey; none are extracted here"},
    {"be1Key": "6.11 project value.completionStatus", "reason": "AI does not emit completionStatus directly. BE1 CandidateValues maps "
     "COMPLETED/IN_PROGRESS after user confirmation; CONTRACTED/missing is omitted"},
)


def be1_mapping(extended=False):
    """Mapping table rows for docs / OpenAPI examples."""
    rows = []
    for ctype, fields in (EXTENDED_FIELDS if extended else FIELDS).items():
        for name, f in fields.items():
            rows.append({"candidateType": ctype, "field": name, "kind": f["kind"], "be1Target": f["be1"],
                         "be1Status": f["be1Status"]})
    return rows
