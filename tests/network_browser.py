"""Run with Python Playwright and Chromium. All traffic is fulfilled by local fixtures."""
from pathlib import Path
from playwright.sync_api import sync_playwright
import json
import os

runtime = (Path(__file__).parents[1] / 'app/src/main/assets/network.js').read_text()
calls = []

def route(req):
    request = req.request
    calls.append(request.url)
    if request.resource_type == 'document':
        req.fulfill(content_type='text/html', body='<title>Fixture</title>')
    else:
        req.fulfill(content_type='application/json', body=json.dumps({
            'sent': request.post_data, 'header': request.headers.get('x-test'), 'value': 1}))

with sync_playwright() as pw:
    browser = pw.chromium.launch(executable_path=os.getenv("CHROMIUM"), args=['--no-sandbox'])
    page = browser.new_page()
    page.set_default_timeout(6000)
    page.on('pageerror', lambda error: print('Error', error))
    logs = []
    page.on('console', lambda msg: logs.append(msg.text))
    page.route('**/*', route)
    page.goto('https://site.test/')
    scripts = [
        ('request', '/echo', '$done({body:$request.body+"!",headers:{"x-test":$argument}})'),
        ('response', '/echo', '''const obj = JSON.parse($response.body);
          obj.value += 1; obj.last=$prefs.valueForKey("last");
          $persistentStore.write("yes","last");
          $done({body:JSON.stringify(obj)});'''),
        ('response', '/fail', 'throw Error("expected")'),
        ('response', '/slow', 'while(true) {}'),
        ('response', '/extra', '''$task.fetch("https://site.test/sub").then(r=>$done({body:r.body}))'''),
        ('response', '[invalid', '$done({})'),
        ('response', '/tiny', '$done({body:"unexpected"})'),
    ]
    config = {'id':'test', 'hosts':['site.test'], 'rules':[
        dict(phase=p, pattern=s, index=i, body=True, argument='ok', timeout=400,
             limit=2 if s == '/tiny' else 10000) for i,(p,s,_) in enumerate(scripts)],
        'scripts': [c for _,_,c in scripts]}
    install = '(' + runtime + ')(' + json.dumps(config) + ')'
    page.evaluate(install)
    page.evaluate(install)
    reply = page.evaluate('''async () => {
      const r = await fetch("/echo",{method:"POST",body:"first"});
      return [r.url, await r.json()];
    }''')
    assert reply == ['https://site.test/echo', dict(sent='first!',header='ok',value=2,last=None)], reply
    for kind in ('text', 'json'):
        reply = page.evaluate('''kind=>new Promise(resolve => {
          const xhr = new XMLHttpRequest(), events=[];
          xhr.open("POST","/echo"); xhr.responseType=kind;
          xhr.onreadystatechange=()=>{if(xhr.readyState===4)events.push(4)};
          xhr.onload=()=>events.push("load");
          xhr.onloadend=()=>resolve([events,kind==="json"?xhr.response:JSON.parse(xhr.responseText)]);
          xhr.send("second");
        })''', kind)
        assert reply == [[4,'load'],dict(sent='second!',header=None,value=2,last='yes')], reply
    for path in ['/fail','/slow','/plain','/tiny','https://other.test/echo','/extra']:
        reply = page.evaluate('async path=>await (await fetch(path)).json()', path)
        assert reply['value'] == 1, reply
    assert any('invalid pattern in rule(s) 6' in msg for msg in logs), logs
    assert any('response skipped: body too large' in msg for msg in logs), logs
    assert 'https://site.test/sub' in calls
    assert calls.count('https://site.test/slow') == calls.count('https://site.test/fail') == 1
    page.evaluate('''() => { const x = new XMLHttpRequest(); x.open("POST","/echo"); x.send("abort"); x.abort(); }''')
    page.wait_for_timeout(150)
    assert calls.count('https://site.test/echo') == 3, calls
    page.reload()
    page.evaluate("() => { window.Worker = class {constructor(){throw Error('blocked')}} }")
    page.evaluate(install)
    assert page.evaluate("async()=> (await (await fetch('/echo')).json()).value") == 1
    browser.close()
    print("Browser checks passed")
