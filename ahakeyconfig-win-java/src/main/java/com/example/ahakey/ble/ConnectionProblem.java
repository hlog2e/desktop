package com.example.ahakey.ble;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * One concrete reason the keyboard is not connected, with the technical
 * facts behind it. The connection problem window shows the explanation for
 * {@link #code()} and offers {@link #detailText()} for copying.
 *
 * @param code          what went wrong
 * @param step          native step that failed (adapter, scan, open_device, services, ...), or empty
 * @param status        GATT status name (Unreachable, AccessDenied, ...), or null
 * @param protocolError ATT protocol error byte, or null
 * @param hresult       Windows error code such as 0x8065000F, or null
 * @param detail        free text from the step (English, for support)
 * @param address       keyboard address, or null
 * @param name          keyboard name, or null
 * @param at            when it happened
 */
public record ConnectionProblem(
    ProblemCode code,
    String step,
    String status,
    Integer protocolError,
    String hresult,
    String detail,
    String address,
    String name,
    Instant at
) {
    private static final DateTimeFormatter TIME =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    public ConnectionProblem {
        step = step == null ? "" : step;
        at = at == null ? Instant.now() : at;
    }

    public static ConnectionProblem of(ProblemCode code, String detail) {
        return new ConnectionProblem(code, "", null, null, null, detail, null, null, Instant.now());
    }

    public ConnectionProblem withKeyboard(String keyboardAddress, String keyboardName) {
        return new ConnectionProblem(code, step, status, protocolError, hresult, detail,
            keyboardAddress, keyboardName, at);
    }

    public ConnectionProblem withCode(ProblemCode newCode, String extraDetail) {
        String combined = detail == null || detail.isBlank() ? extraDetail
            : extraDetail == null || extraDetail.isBlank() ? detail
            : extraDetail + " / " + detail;
        return new ConnectionProblem(newCode, step, status, protocolError, hresult, combined,
            address, name, at);
    }

    /** Short technical summary for logs, e.g. {@code UNREACHABLE at services (Unreachable)}. */
    public String summary() {
        StringBuilder text = new StringBuilder(code.name());
        if (!step.isEmpty()) text.append(" at ").append(step);
        if (status != null) text.append(" (").append(status);
        if (protocolError != null) {
            text.append(status != null ? ", " : " (")
                .append(String.format("ATT 0x%02X", protocolError));
        }
        if (status != null || protocolError != null) text.append(')');
        if (hresult != null) text.append(' ').append(hresult);
        return text.toString();
    }

    /** Multi-line facts for the "자세한 정보" area and the copy button. */
    public String detailText() {
        StringBuilder text = new StringBuilder();
        line(text, "code", code.name());
        line(text, "step", step.isEmpty() ? null : step);
        line(text, "gatt_status", status);
        line(text, "att_error", protocolError == null ? null : String.format("0x%02X", protocolError));
        line(text, "hresult", hresult);
        line(text, "keyboard", name == null && address == null ? null
            : (name == null ? "" : name) + (address == null ? "" : " [" + address + "]"));
        line(text, "detail", detail);
        line(text, "time", TIME.format(at));
        return text.toString();
    }

    private static void line(StringBuilder text, String label, String value) {
        if (value == null || value.isBlank()) return;
        text.append(label).append(": ").append(value).append('\n');
    }
}
