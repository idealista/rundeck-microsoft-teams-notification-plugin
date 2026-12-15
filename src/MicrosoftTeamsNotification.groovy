import com.dtolabs.rundeck.plugins.notification.NotificationPlugin
import groovy.json.JsonOutput

import java.text.SimpleDateFormat

// Helpers are local closures so the handler closures capture them lexically,
// whatever delegate Rundeck gives the handlers.

def RUNDECK_LOGO = 'https://raw.githubusercontent.com/rundeck/rundeck/main/rundeckapp/grails-app/assets/images/logos/rundeck2-icon-32.png'

def formatDate = { value ->
    if (value == null) {
        return null
    }
    if (value instanceof Date) {
        return new SimpleDateFormat('dd/MM/yyyy HH:mm:ss').format(value)
    }
    return value.toString()
}

def formatDuration = { Long millis ->
    if (millis == null || millis < 0) {
        return null
    }
    long seconds = Math.round(millis / 1000d)
    long hours = seconds.intdiv(3600)
    long minutes = (seconds % 3600).intdiv(60)
    long secs = seconds % 60
    if (hours > 0) {
        return "${hours} h ${minutes} min"
    }
    if (minutes > 0) {
        return "${minutes} min ${secs} s"
    }
    return "${secs} s"
}

def toLong = { value ->
    if (value == null) {
        return null
    }
    try {
        return value as Long
    } catch (Exception ignored) {
        return null
    }
}

def STATUS_TEXT = [
    START            : [verb: 'has started', color: 'Accent'],
    SUCCESS          : [verb: 'completed successfully', color: 'Good'],
    FAILURE          : [verb: 'failed', color: 'Attention'],
    aborted          : [verb: 'was aborted', color: 'Warning'],
    timedout         : [verb: 'timed out', color: 'Attention'],
    'failed-with-retry': [verb: 'failed and will be retried', color: 'Warning']
]

def buildCard = { String trigger, Map execution ->
    Map job = (execution.job ?: [:]) as Map
    Map contextJob = ((execution.context ?: [:]) as Map).job as Map ?: [:]
    String status = execution.status?.toString()

    // A failure trigger covers aborted and timed out executions too: say which one it was.
    Map look = (trigger == 'FAILURE' && STATUS_TEXT[status]) ? STATUS_TEXT[status] : STATUS_TEXT[trigger]
    String jobPath = [job.group, job.name].findAll { it }.join('/')
    String title = "The job ${execution.project} » ${jobPath} #${execution.id} ${look.verb}"

    Long started = toLong(execution.dateStartedUnixtime)
    Long ended = toLong(execution.dateEndedUnixtime)
    String duration = (started != null && ended != null) ? formatDuration(ended - started) : null
    String average = formatDuration(toLong(job.averageDuration))

    String startedBy = execution.user?.toString()
    String executionType = contextJob.executionType?.toString()
    if (startedBy && executionType?.contains('scheduled')) {
        startedBy = "Schedule (${startedBy})"
    }

    def facts = []
    def addFact = { String factTitle, value ->
        if (value != null && value.toString().trim()) {
            facts << [title: factTitle, value: value.toString()]
        }
    }
    addFact('Project', execution.project)
    addFact('Group', job.group)
    addFact('Job', job.name)
    addFact('Execution', "#${execution.id}")
    addFact('Status', status)
    if (trigger != 'START') {
        addFact('Duration', average ? "${duration ?: '?'} (average ${average})" : duration)
    }
    addFact('Started at', formatDate(execution.dateStarted))
    if (trigger != 'START') {
        addFact('Ended at', formatDate(execution.dateEnded))
    }
    addFact('Started by', startedBy)
    addFact('Failed nodes', execution.failedNodeListString)
    addFact('Aborted by', execution.abortedby)
    Integer attempt = toLong(contextJob.retryAttempt) as Integer
    if (attempt) {
        addFact('Retry attempt', attempt)
    }

    def actions = []
    if (execution.href) {
        actions << [type: 'Action.OpenUrl', title: 'Open execution', url: execution.href.toString()]
    }
    if (job.href) {
        actions << [type: 'Action.OpenUrl', title: 'Open job', url: job.href.toString()]
    }

    def body = [
        [type: 'TextBlock', size: 'Medium', weight: 'Bolder', text: title, wrap: true],
        [
            type   : 'ColumnSet',
            columns: [
                [type: 'Column', width: 'auto', items: [[type: 'Image', url: RUNDECK_LOGO, altText: 'Rundeck', size: 'Small']]],
                [type: 'Column', width: 'stretch', items: [
                    [type: 'TextBlock', weight: 'Bolder', text: 'Rundeck Job Notification', wrap: true],
                    [type: 'TextBlock', spacing: 'None', text: formatDate(execution.dateEnded ?: execution.dateStarted) ?: '', isSubtle: true, wrap: true]
                ]]
            ]
        ],
        [type: 'TextBlock', weight: 'Bolder', color: look.color, text: (status ?: trigger).toUpperCase(), wrap: true],
        [type: 'FactSet', facts: facts]
    ]
    if (job.description) {
        body << [type: 'TextBlock', text: job.description.toString(), isSubtle: true, wrap: true, spacing: 'Medium']
    }

    return [
        type       : 'message',
        attachments: [[
            contentType: 'application/vnd.microsoft.card.adaptive',
            contentUrl : null,
            content    : [
                '$schema': 'http://adaptivecards.io/schemas/adaptive-card.json',
                type     : 'AdaptiveCard',
                version  : '1.4',
                body     : body,
                actions  : actions
            ]
        ]]
    ]
}

// Posts the card from the JVM: no shell, so quotes in job names cannot break the request
// and the webhook URL never shows up in a process list.
def send = { Map configuration, Map card ->
    String url = (configuration.webhook_url ?: configuration.workflow_url)?.toString()?.trim()
    if (!url) {
        System.err.println('MicrosoftTeamsNotification: no webhook_url or workflow_url configured')
        return false
    }
    try {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection()
        connection.requestMethod = 'POST'
        connection.doOutput = true
        connection.connectTimeout = 10000
        connection.readTimeout = 20000
        connection.setRequestProperty('Content-Type', 'application/json; charset=UTF-8')
        connection.outputStream.withStream { it.write(JsonOutput.toJson(card).getBytes('UTF-8')) }
        int code = connection.responseCode
        if (code >= 300) {
            String error = connection.errorStream?.getText('UTF-8')
            System.err.println("MicrosoftTeamsNotification: webhook answered HTTP ${code} ${error ?: ''}")
            return false
        }
        return true
    } catch (Exception e) {
        System.err.println("MicrosoftTeamsNotification: could not post to the webhook: ${e.class.simpleName}: ${e.message}")
        return false
    }
}

rundeckPlugin(NotificationPlugin) {
    title = 'Microsoft Teams notification Plugin'
    description = 'Sends an Adaptive Card to a Microsoft Teams channel through a Workflows webhook (Workflows -> Create flow from templates -> Post a workflow when a webhook request is received).'

    configuration {
        webhook_url title: 'Webhook URL', required: false, type: 'String', description: 'URL of the Teams Workflows webhook.'
        workflow_url title: 'Workflow URL (deprecated)', required: false, type: 'String', description: 'Same as Webhook URL, kept for jobs configured with plugin 1.x. Used only when Webhook URL is empty.'
    }

    onstart { Map execution, Map configuration ->
        send(configuration, buildCard('START', execution))
    }

    onsuccess { Map execution, Map configuration ->
        send(configuration, buildCard('SUCCESS', execution))
    }

    onfailure { Map execution, Map configuration ->
        send(configuration, buildCard('FAILURE', execution))
    }
}
