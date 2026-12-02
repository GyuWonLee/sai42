package a509.sai42.reanalysis.adapter;
import java.util.UUID;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.Producer;
/** Trusted dispatch provenance supplied by the source owner, never inferred from payload fields. */
public interface ReanalysisProducerSource { Producer producer(UUID dispatchRequestId); }
