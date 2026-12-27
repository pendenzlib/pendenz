/*
 * What the examples of the documentation take from the application around them: its services, its
 * payloads and task types, and the queue. An example that declares one of these names itself uses its
 * own. Nothing here is run, so a value that only has to have a type is notRun.
 */
@file:Suppress("unused", "TooManyFunctions")

package documentation

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskHandler
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.schema.TaskTable
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import jakarta.servlet.ServletContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.Serializable
import org.slf4j.Logger
import org.springframework.transaction.PlatformTransactionManager
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import javax.sql.DataSource

private val notRun: Nothing get() = error("the examples are compiled, not run")

// The queue and what it is built from

val dataSource: DataSource get() = notRun
val connection: Connection get() = notRun
val transactionManager: PlatformTransactionManager get() = notRun
val applicationScope: CoroutineScope get() = notRun
val table: TaskTable<Long> get() = notRun
val pendenz: Pendenz<Long> get() = notRun
val meterRegistry: MeterRegistry get() = notRun
val timer: Timer get() = notRun
val failures: Counter get() = notRun
val servletContext: ServletContext get() = notRun
val log: Logger get() = notRun

// Payloads and their types

@Serializable
data class SendInvoice(
    val invoiceId: Long,
    val customer: String,
)

@Serializable
data class SendReminder(
    val invoiceId: Long,
)

@Serializable
data class StartInvoiceRun(
    val description: String,
)

@Serializable
data class Reminder(
    val invoiceId: Long,
)

@Serializable
data class SyncCustomer(
    val customerId: Long,
    val partner: String,
)

@Serializable
data class ImportOrders(
    val shopId: Long,
)

@Serializable
data class ImportOrder(
    val number: String,
)

@Serializable
data class Repository(
    val id: Long,
)

@Serializable
data class ReportRequest(
    val scope: String,
)

@Serializable
data class Escalation(
    val ticketId: Long,
)

@Serializable
data class Ticket(
    val id: Long,
)

@Serializable
data class Score(
    val value: Int,
)

@Serializable
data class Refund(
    val amount: Int,
)

@Serializable
data class Notify(
    val customerId: Long,
)

@Serializable
data class ImportFile(
    val path: String,
)

@Serializable
data class Charge(
    val amount: Int,
)

@Serializable
data class PartnerCall(
    val partner: String,
)

@Serializable
data class SyncLedger(
    val ledgerId: Long,
)

@Serializable
data class Mail(
    val recipient: String,
)

@Serializable
data class Report(
    val month: String,
)

@Serializable
data class CloseInvoice(
    val invoiceId: Long,
)

@Serializable
data class Reindex(
    val productId: Long,
    val fields: List<String>,
)

@Serializable
data class ArchiveOrder(
    val orderId: Long,
)

val sendInvoiceType: TaskType<SendInvoice> get() = notRun
val sendReminderType: TaskType<SendReminder> get() = notRun
val startInvoiceRunType: TaskType<StartInvoiceRun> get() = notRun
val notifyType: TaskType<Notify> get() = notRun
val remindType: TaskType<Reminder> get() = notRun
val syncCustomerType: TaskType<SyncCustomer> get() = notRun
val importOrdersType: TaskType<ImportOrders> get() = notRun
val importOrder: TaskType<ImportOrder> get() = notRun
val scanRepositoriesType: TaskType<Repository> get() = notRun
val computeTrendsType: TaskType<Repository> get() = notRun
val countStarsType: TaskType<Repository> get() = notRun
val nightlyReportType: TaskType<ReportRequest> get() = notRun
val monthlyReportType: TaskType<Report> get() = notRun
val escalateTicketType: TaskType<Escalation> get() = notRun

// Handlers

class SendInvoiceHandler(
    private val dataSource: DataSource,
    private val sendMail: (Long) -> Unit,
) : TaskHandler<Long, SendInvoice> {
    override suspend fun handle(
        context: TaskContext<Long>,
        payload: SendInvoice,
    ) = notRun
}

class SendReminderHandler(
    private val invoices: InvoiceRepository,
) : TaskHandler<Long, SendReminder> {
    override suspend fun handle(
        context: TaskContext<Long>,
        payload: SendReminder,
    ) = notRun
}

class ScanHandler(
    private val repositories: RepositoryStore,
) : TaskHandler<Long, Repository> {
    override suspend fun handle(
        context: TaskContext<Long>,
        payload: Repository,
    ) = notRun
}

class TrendHandler(
    private val repositories: RepositoryStore,
) : TaskHandler<Long, Repository> {
    override suspend fun handle(
        context: TaskContext<Long>,
        payload: Repository,
    ) = notRun
}

class ImportOrdersHandler(
    private val shop: ShopClient,
) : TaskHandler<Long, ImportOrders> {
    override suspend fun handle(
        context: TaskContext<Long>,
        payload: ImportOrders,
    ) = notRun
}

class ReportHandler(
    private val reports: ReportStore,
) : TaskHandler<Long, ReportRequest> {
    override suspend fun handle(
        context: TaskContext<Long>,
        payload: ReportRequest,
    ) = notRun
}

// Services of the application

interface MailService {
    fun send(message: Any)

    fun send(invoiceId: Long)

    fun sendInvoice(invoiceId: Long)
}

interface InvoiceRepository {
    fun save(invoice: Invoice)

    fun markBilled(
        connection: Connection,
        invoiceId: Long,
    )

    fun markSent(
        connection: Connection,
        invoiceId: Long,
    )
}

interface InvoiceService {
    fun send(invoiceId: Long)
}

interface RepositoryStore

interface ShopClient

interface ReportStore

interface PartnerApi {
    fun push(customer: SyncCustomer): PartnerResponse
}

class PartnerResponse(
    val status: Int,
    val retryAfter: Duration,
    val body: String,
)

interface ScoreModel {
    fun score(ticket: Ticket): Score
}

interface PaymentService {
    fun refund(refund: Refund)
}

interface GithubClient {
    fun countStars(repository: Repository)
}

interface AgentSwitch {
    fun isOn(type: String): Boolean
}

interface JdbcStatements {
    fun update(
        sql: String,
        vararg values: Any,
    ): Int
}

interface TextCipher {
    fun encrypt(text: String): String

    fun decrypt(text: String): String
}

interface Billing {
    fun send(invoiceId: Long)
}

/** Stands for the class of Spring Security, which no module depends on. */
object SecurityContextHolder {
    fun getContext(): SecurityContext = notRun
}

interface SecurityContext {
    val authentication: Authentication?
}

interface Authentication {
    val name: String
}

class CardDeclinedException : RuntimeException()

val mail: MailService get() = notRun
val invoices: InvoiceRepository get() = notRun
val invoiceRepository: InvoiceRepository get() = notRun
val invoiceService: InvoiceService get() = notRun
val repositories: RepositoryStore get() = notRun
val shop: ShopClient get() = notRun
val reports: ReportStore get() = notRun
val partnerApi: PartnerApi get() = notRun
val model: ScoreModel get() = notRun
val payments: PaymentService get() = notRun
val github: GithubClient get() = notRun
val agentSwitch: AgentSwitch get() = notRun
val jdbc: JdbcStatements get() = notRun
val textCipher: TextCipher get() = notRun

// Data of the application

class Invoice(
    val id: Long,
    val customer: String,
)

class Product(
    val id: Long,
)

class User(
    val name: String,
    val email: String,
) {
    fun may(
        action: String,
        type: String,
    ): Boolean = notRun
}

class NotFound(
    taskId: Long,
) : RuntimeException("no task $taskId")

class Forbidden(
    message: String = "not allowed",
) : RuntimeException(message)

const val UNSENT_INVOICES = "SELECT i.id AS invoice_id, i.customer FROM invoice i WHERE i.sent_at IS NULL"

val id: Long get() = notRun
val invoiceId: Long get() = notRun
val customer: String get() = notRun
val invoice: SendInvoice get() = notRun
val orders: List<ImportOrder> get() = notRun
val product: Product get() = notRun
val changedFields: List<String> get() = notRun
val cycleOfTheTask: Long? get() = notRun
val sent: MutableList<Long> get() = notRun
val currentUser: ThreadLocal<User> get() = notRun
val schema: String get() = notRun

val tomorrow: Instant get() = notRun
val monday: Instant get() = notRun
val firstOfJanuary: Instant get() = notRun
val secondOfJanuary: Instant get() = notRun
val firstOfFebruary: Instant get() = notRun
val berlin: ZoneId get() = notRun
