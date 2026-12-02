package a509.sai42.analysis.llm.api;

import java.util.*;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse.Citation;

/** Source uncertainty is not a company failure, a zero score, or authority to adopt a candidate. */
public record ExtractionReview(List<Issue> issues,List<ProcessingNote> processingNotes) {
    public static final String SCHEMA="extraction-response-v4-scoped";
    public enum Scope { WHOLE_INPUT, ELIGIBILITY, OFFICIAL_SCORING, TASK_FIT }
    public enum Reason { SOURCE_CONFLICT, SOURCE_MISSING, INTERPRETATION_REQUIRED }
    public enum NoteCode { EXAMPLE_NOT_A_CRITERION, PARENT_POINTS_NOT_DOUBLE_COUNTED,
        NO_MINIMUM_INFERRED, NO_BONUS_FOUND, MISSING_OPTIONAL_UNIT_PRESERVED }
    public record Issue(String issueId,Reason reason,Scope scope,List<String> candidateIds,String detail,List<Citation> citations) {
        public Issue { candidateIds=List.copyOf(candidateIds);citations=List.copyOf(citations); }
    }
    public record ProcessingNote(NoteCode code,String detail,List<Citation> citations) {
        public ProcessingNote { citations=List.copyOf(citations); }
    }
    public ExtractionReview { issues=List.copyOf(issues);processingNotes=List.copyOf(processingNotes); }
}
