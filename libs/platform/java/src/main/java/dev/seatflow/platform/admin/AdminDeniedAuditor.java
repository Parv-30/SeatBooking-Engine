package dev.seatflow.platform.admin;

import dev.seatflow.events.Actor;
import dev.seatflow.platform.security.AdminDenial;
import dev.seatflow.platform.security.AdminDenialAudit;
import java.util.regex.Pattern;

/** Records every refused authenticated request under {@code /admin/**} as {@code AdminActionDenied}. */
public final class AdminDeniedAuditor implements AdminDenialAudit {

    private static final Pattern UUID_SEGMENT = Pattern.compile(
            "(?<=/)[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}(?=/|$)");

    private final AdminAudit audit;

    AdminDeniedAuditor(AdminAudit audit) {
        this.audit = audit;
    }

    @Override
    public void denied(AdminDenial denial) {
        var segment = UUID_SEGMENT.matcher(denial.path());
        String target = denial.path();
        String path = denial.path();
        if (segment.find()) {
            target = segment.group();
            path = path.substring(0, segment.start()) + "{id}" + path.substring(segment.end());
        }
        String role = denial.actorRoles().contains("support") ? "support"
                : denial.actorRoles().contains("customer") ? "customer" : "system";
        audit.write("AdminActionDenied", new Actor(denial.actorId(), role),
                denial.method() + " " + path, target, "FORBIDDEN", null);
    }
}
