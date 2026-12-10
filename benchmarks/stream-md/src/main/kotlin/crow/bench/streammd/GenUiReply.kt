package crow.bench.streammd

/**
 * Mixed Markdown + 30-node `crow-ui` card reply covering all 18 v1 standard components, used for
 * the 120 Hz real-phone streaming and local-interaction benchmark (`RAVEN-R10.md` §7.2).
 */
internal val GenUiReply: String =
    """
Here's a 2-day Kyoto itinerary you can adjust live before saving.

```crow-ui
{"v":1,"op":"meta","id":"kyoto-bench","title":"Kyoto Weekend","fallback":"2-day Kyoto plan: Saturday Fushimi Inari & Gion, Sunday Arashiyama."}
{"op":"state","path":"/day","value":"sat"}
{"op":"state","path":"/budget","value":180}
{"op":"state","path":"/remind","value":true}
{"op":"state","path":"/pace","value":"balanced"}
{"op":"state","path":"/note","value":""}
{"op":"node","id":"root","type":"Card","props":{"title":"Kyoto Weekend","subtitle":"2-day interactive plan"},"children":["badges","metrics","div1","budget-summary","chart","div2","tabs","div3","controls","faq","actions"]}
{"op":"node","id":"badges","type":"Flow","props":{"gap":"xs"},"children":["b1","b2","b3"]}
{"op":"node","id":"b1","type":"Badge","props":{"label":"2 days","variant":"secondary"}}
{"op":"node","id":"b2","type":"Badge","props":{"label":"Spring","variant":"outline"}}
{"op":"node","id":"b3","type":"Badge","props":{"label":"Direct rail","variant":"default"}}
{"op":"node","id":"metrics","type":"Row","props":{"gap":"sm"},"children":["m1","m2","m3"]}
{"op":"node","id":"m1","type":"Metric","props":{"label":"Daily budget","value":"${'$'}{{/budget}}","delta":"Live","trend":"flat"}}
{"op":"node","id":"m2","type":"Metric","props":{"label":"Walking","value":"14 km","delta":"+2 km","trend":"up"}}
{"op":"node","id":"m3","type":"Metric","props":{"label":"Transit","value":"4 hops","delta":"-1","trend":"down"}}
{"op":"node","id":"div1","type":"Divider","props":{}}
{"op":"node","id":"budget-summary","type":"Text","props":{"text":"Planned spend: ${'$'}{{/budget}} USD · Day: {{/day}} · Pace: {{/pace}}","variant":"body"}}
{"op":"node","id":"chart","type":"Chart","props":{"kind":"bar","title":"Estimated spend","unit":"USD","series":[{"label":"Stay","value":120},{"label":"Food","value":65,"tone":"accent"},{"label":"Rail","value":38,"tone":"positive"},{"label":"Sites","value":27,"tone":"warning"}]}}
{"op":"node","id":"div2","type":"Divider","props":{}}
{"op":"node","id":"tabs","type":"Tabs","props":{"bind":"/day","tabs":[{"id":"sat","label":"Sat"},{"id":"sun","label":"Sun"}]},"children":["sat-col","sun-col"]}
{"op":"node","id":"sat-col","type":"Column","props":{"gap":"sm"},"children":["sat-note","sat-steps"]}
{"op":"node","id":"sat-note","type":"Text","props":{"text":"Start early at Fushimi Inari before tour buses arrive.","variant":"caption","tone":"muted"}}
{"op":"node","id":"sat-steps","type":"StepList","props":{"steps":[{"title":"Fushimi Inari","subtitle":"07:30 · South gates","status":"done"},{"title":"Kiyomizu-dera","subtitle":"11:00 · Higashiyama walk","status":"current"},{"title":"Gion dinner","subtitle":"18:30 · Pontocho","status":"pending"}]}}
{"op":"node","id":"sun-col","type":"Column","props":{"gap":"sm"},"children":["sun-note","sun-kv"]}
{"op":"node","id":"sun-note","type":"Text","props":{"text":"West Kyoto pairs bamboo groves with a quiet afternoon river walk.","variant":"caption","tone":"muted"}}
{"op":"node","id":"sun-kv","type":"KeyValueList","props":{"items":[{"label":"08:00","value":"Arashiyama Bamboo"},{"label":"10:30","value":"Tenryu-ji Garden"},{"label":"14:00","value":"Katsura River","caption":"Boat rental optional"}]}}
{"op":"node","id":"div3","type":"Divider","props":{}}
{"op":"node","id":"controls","type":"Column","props":{"gap":"md"},"children":["slider","remind","pace","note"]}
{"op":"node","id":"slider","type":"Slider","props":{"bind":"/budget","label":"Daily budget","min":50,"max":400,"step":10,"unit":"USD"}}
{"op":"node","id":"remind","type":"Toggle","props":{"bind":"/remind","label":"Morning transit alerts","subtitle":"Send 30 min before first train","kind":"switch"}}
{"op":"node","id":"pace","type":"ChoiceGroup","props":{"bind":"/pace","label":"Walking pace","style":"segmented","options":[{"value":"relaxed","label":"Relaxed"},{"value":"balanced","label":"Balanced"},{"value":"brisk","label":"Brisk"}]}}
{"op":"node","id":"note","type":"TextInput","props":{"bind":"/note","label":"Dietary or timing note","placeholder":"e.g. vegetarian dinner"}}
{"op":"node","id":"faq","type":"Accordion","props":{"items":[{"id":"ic","title":"IC card","body":"Use Suica or ICOCA on JR and subway lines."},{"id":"bag","title":"Luggage","body":"Coin lockers sit by Kyoto Station central exit."}]}}
{"op":"node","id":"actions","type":"Row","props":{"gap":"sm","justify":"end"},"children":["btn-reset","btn-save"]}
{"op":"node","id":"btn-reset","type":"Button","props":{"label":"Reset","variant":"outline"},"on":{"click":{"action":"set_state","path":"/budget","value":180}}}
{"op":"node","id":"btn-save","type":"Button","props":{"label":"Save plan","variant":"primary","icon":"check"},"on":{"click":{"action":"send_message","text":"Save Kyoto plan","includeState":["/day","/budget","/pace","/remind"]}}}
```

Adjust the **daily budget** or switch between Saturday and Sunday above, then tap **Save plan** when it looks right.
    """.trimIndent()

/**
 * 80-node JSONL spec (at `GenUiSpec.MAX_NODES`) for measuring per-line `GenUiStreamParser` latency
 * on the phone (`RAVEN-R10.md` §7.2: target `< 0.2 ms` p99 per line).
 */
internal val GenUiSpec80Lines: List<String> = buildList {
    add("""{"v":1,"op":"meta","id":"bench-80","title":"80-Node Spec","fallback":"80-node benchmark spec."}""")
    for (i in 0 until 8) {
        add("""{"op":"state","path":"/v$i","value":${i * 10}}""")
    }
    // 1 root Card + 7 Columns + 72 leaf nodes = 80 nodes total (<= 40 children per container).
    val colIds = (0 until 7).map { "\"c$it\"" }.joinToString(",")
    add("""{"op":"node","id":"root","type":"Card","props":{"title":"80-Node Spec","subtitle":"Parse benchmark"},"children":[$colIds]}""")
    var leaf = 0
    for (c in 0 until 7) {
        val count = if (c < 6) 10 else 12
        val children = (0 until count).map { "\"n${leaf + it}\"" }.joinToString(",")
        add("""{"op":"node","id":"c$c","type":"Column","props":{"gap":"xs"},"children":[$children]}""")
        for (j in 0 until count) {
            val id = "n$leaf"
            val line =
                when (leaf % 4) {
                    0 -> """{"op":"node","id":"$id","type":"Metric","props":{"label":"Item $leaf","value":"${'$'}{{/v${leaf % 8}}}","delta":"+1%","trend":"up"}}"""
                    1 -> """{"op":"node","id":"$id","type":"Text","props":{"text":"Detail line $leaf for {{/v${leaf % 8}}}","variant":"body"}}"""
                    2 -> """{"op":"node","id":"$id","type":"Badge","props":{"label":"Tag $leaf","variant":"secondary"}}"""
                    else -> """{"op":"node","id":"$id","type":"Button","props":{"label":"Action $leaf","variant":"outline"},"on":{"click":{"action":"set_state","path":"/v${leaf % 8}","value":$leaf}}}"""
                }
            add(line)
            leaf++
        }
    }
}
