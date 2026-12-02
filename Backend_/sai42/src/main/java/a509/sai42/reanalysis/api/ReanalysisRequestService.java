package a509.sai42.reanalysis.api;

/** The outbox sender calls outside its claim transaction; acceptance opens/joins REQUIRED. */
public interface ReanalysisRequestService {
    ReanalysisAcceptanceResult request(ReanalysisRequestCommand command);
}
