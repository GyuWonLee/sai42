package a509.sai42.conversation;

import java.util.Map;
import java.util.UUID;
import a509.sai42.company.api.*;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.*;

/** A persisted public room never gains company-data access after promotion. */
final class ChatAccess {
    static boolean trial(Map<String,Object> room) { return "PUBLIC_ONLY".equals(room.get("chat_data_basis")); }
    static String basis(MembershipQueryService members, UUID user, UUID company) {
        try { members.requireConnectedMember(user,company); return "COMPANY_SHARED"; }
        catch(BusinessException denied) {
            if(denied.getErrorCode()!=CommonErrorCode.AFFILIATION_VERIFICATION_REQUIRED)throw denied;
            var access=members.requirePublicViewer(user,company);
            if(access.companyRole()!=CompanyRole.ADMIN_CANDIDATE || access.dataBasis()!=DataBasis.PUBLIC_ONLY)throw denied;
            return "PUBLIC_ONLY";
        }
    }
    static void require(MembershipQueryService members, UUID user, Map<String,Object> room) {
        UUID company=(UUID)room.get("company_id");
        if(trial(room))members.requirePublicViewer(user,company);
        else members.requireConnectedMember(user,company);
    }
}
