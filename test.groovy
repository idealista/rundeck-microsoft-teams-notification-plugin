// Offline test: runs the plugin with a stub of the Rundeck DSL and posts to a local
// HTTP server instead of Teams, then prints each card.
//   groovy test.groovy                 -> prints the cards
//   groovy test.groovy <webhook-url>   -> also sends the FAILURE card to that webhook
import com.sun.net.httpserver.HttpServer
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

def loader = new GroovyClassLoader(this.class.classLoader)
loader.parseClass('package com.dtolabs.rundeck.plugins.notification; interface NotificationPlugin {}')

class PluginStub {
    Map handlers = [:]
    Map props = [:]
    def configuration(Closure c) {}
    def propertyMissing(String name, value) { props[name] = value }
    def methodMissing(String name, args) {
        if (name.startsWith('on')) { handlers[name] = args[0] }
    }
}

def stub = new PluginStub()
def binding = new Binding(rundeckPlugin: { Class type, Closure body ->
    body.delegate = stub
    body.resolveStrategy = Closure.DELEGATE_FIRST
    body()
})
new GroovyShell(loader, binding).evaluate(new File('src/MicrosoftTeamsNotification.groovy'))

def received = []
def server = HttpServer.create(new InetSocketAddress('127.0.0.1', 0), 0)
server.createContext('/') { exchange ->
    received << new JsonSlurper().parse(exchange.requestBody, 'UTF-8')
    exchange.sendResponseHeaders(202, -1)
    exchange.close()
}
server.start()
def localUrl = "http://127.0.0.1:${server.address.port}/hook"

def started = Date.parse('yyyy-MM-dd HH:mm:ss', '2026-12-14 14:30:00')
def ended = Date.parse('yyyy-MM-dd HH:mm:ss', '2026-12-14 14:40:01')
def execution = [
    id                  : 5082620,
    href                : 'http://rundeck.example/project/avaibook-legacy/execution/follow/5082620',
    status              : 'failed',
    user                : 'deployer',
    dateStarted         : started,
    dateStartedUnixtime : started.time,
    dateEnded           : ended,
    dateEndedUnixtime   : ended.time + 32,
    project             : 'avaibook-legacy',
    failedNodeListString: 'node-1',
    abortedby           : null,
    job                 : [
        id             : 'uuid',
        href           : 'http://rundeck.example/project/avaibook-legacy/job/show/uuid',
        name           : "PRO BACK Control abuso planes (it's \"quoted\")",
        group          : 'PRO',
        description    : 'Daily check',
        averageDuration: 125000
    ],
    context             : [job: [executionType: 'scheduled', retryAttempt: '0']]
]

assert stub.handlers.keySet() == ['onstart', 'onsuccess', 'onfailure'] as Set
assert stub.handlers.onfailure.call(execution, [workflow_url: localUrl])      // legacy key
assert stub.handlers.onsuccess.call(execution + [status: 'succeeded'], [webhook_url: localUrl])
assert stub.handlers.onstart.call(execution + [status: 'running', dateEnded: null, dateEndedUnixtime: null], [webhook_url: localUrl])
assert stub.handlers.onfailure.call(execution + [status: 'timedout'], [webhook_url: localUrl])
assert !stub.handlers.onfailure.call(execution, [:])                         // no URL: reported, not thrown
server.stop(0)

assert received.size() == 4
received.each { println JsonOutput.prettyPrint(JsonOutput.toJson(it)); println '-' * 60 }
assert received[0].attachments[0].content.body[0].text.endsWith('failed')
assert received[3].attachments[0].content.body[0].text.endsWith('timed out')

if (args) {
    assert stub.handlers.onfailure.call(execution, [webhook_url: args[0]])
    println 'FAILURE card sent to the given webhook'
}
println 'OK'
