package com.akbank.analytics.applications.bo.universesecurity;

import com.crystaldecisions.sdk.exception.SDKException;
import com.crystaldecisions.sdk.occa.infostore.IExplicitPrincipal;
import com.crystaldecisions.sdk.occa.infostore.IExplicitPrincipals;
import com.crystaldecisions.sdk.occa.infostore.IExplicitRole;
import com.crystaldecisions.sdk.occa.infostore.IExplicitRoles;
import com.crystaldecisions.sdk.occa.infostore.IInfoObject;
import com.crystaldecisions.sdk.occa.infostore.ISecurityInfo2;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CMC > (universe) > User Security işlemlerinin Enterprise Java SDK karşılıkları.
 * SDK'ya dokunan kod sadece burada; gerçek SDK'da imza farkı çıkarsa yalnız bu dosya değişir.
 *
 * CMC karşılığı: User Security > Add Principals > grup > Assign Security > Access Levels > access level ekle.
 * Sadece EKLER: mevcut principal'lara, access level'lara ve advanced rights'a dokunmaz; inheritance aynen kalır.
 */
final class SecurityOps {

    private SecurityOps() { }

    /** Nesnedeki açık (explicit) principal'lar ve her birinin access level ID'leri. */
    static Map<Integer, List<Integer>> explicitAccessLevels(IInfoObject o) throws SDKException {
        Map<Integer, List<Integer>> result = new LinkedHashMap<>();
        ISecurityInfo2 sec = o.getSecurityInfo2();
        IExplicitPrincipals principals = sec.getExplicitPrincipals();
        for (Iterator<?> it = principals.iterator(); it.hasNext(); ) {
            IExplicitPrincipal p = (IExplicitPrincipal) it.next();
            List<Integer> roles = new ArrayList<>();
            for (Iterator<?> rit = p.getRoles().iterator(); rit.hasNext(); ) {
                roles.add(((IExplicitRole) rit.next()).getID());
            }
            result.put(p.getID(), roles);
        }
        return result;
    }

    static boolean hasAccessLevel(Map<Integer, List<Integer>> explicit, int principalId, int roleId) {
        List<Integer> roles = explicit.get(principalId);
        return roles != null && roles.contains(roleId);
    }

    /** Grubu (yoksa) principal olarak ekler ve access level'ı atar. Kaydetmez: commit çağıran tarafta. */
    static void addAccessLevel(IInfoObject o, int principalId, int roleId) throws SDKException {
        IExplicitPrincipals principals = o.getSecurityInfo2().getExplicitPrincipals();
        IExplicitPrincipal target = null;
        for (Iterator<?> it = principals.iterator(); it.hasNext(); ) {
            IExplicitPrincipal p = (IExplicitPrincipal) it.next();
            if (p.getID() == principalId) { target = p; break; }
        }
        if (target == null) target = principals.add(principalId);
        IExplicitRoles roles = target.getRoles();
        for (Iterator<?> it = roles.iterator(); it.hasNext(); ) {
            if (((IExplicitRole) it.next()).getID() == roleId) return;   // zaten var
        }
        roles.add(roleId);
    }
}
