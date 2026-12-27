package documentation;

import io.github.pendenzlib.TaskType;
import io.github.pendenzlib.RetryPolicy;
import io.github.pendenzlib.javaapi.PendenzJava;
import java.time.Instant;
import java.util.List;
import javax.sql.DataSource;

/** What the Java examples take from the application around them; the counterpart of {@code Application.kt}. */
final class JavaApplication {
    static final DataSource dataSource = null;
    static final PendenzJava<Long> pendenz = null;
    static final TaskType<SendInvoice> sendInvoiceType = null;
    static final RetryPolicy retryPolicy = null;
    static final InvoiceService invoiceService = null;
    static final List<String> sent = null;
    static final Instant failedAt = null;
    static final long cycleId = 1L;

    private JavaApplication() {}

    record SendInvoice(long invoiceId, String customer) {}
}
