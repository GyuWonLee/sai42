package a509.sai42.reanalysis.api;

import java.util.Map;
import java.util.UUID;
import a509.sai42.common.domain.DataBasis;

/** Adapter must obtain validated interest criteria through BE1's public contract.
 * Empty means confirmed no interests. Missing adapter/errors must never expand the search.
 * This consumer port does not prescribe BE1/BE2's still pending public DTO field names.
 */
public interface ReanalysisInterestSource {
    Map<String,Object> criteria(UUID companyId, DataBasis basis);
}
