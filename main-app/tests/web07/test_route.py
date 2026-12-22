"""Exercise the shipped JS modules together with an offline Android bridge."""
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'ux'))
from test_ux import BASE_URL, make_route_handler, install_mock_host_script, find_browser_executable
from playwright.sync_api import sync_playwright

HOST = """
window.route = 'native';
window.MiuinHost.webState = () => JSON.stringify({
  enabled: route !== 'off', mode: route === 'native' ? 'auto' : route,
  nativeWeb: route === 'native', blocked: false, reason: '',
  provider: route === 'ask' ? 'duckduckgo' : 'deepseek'
});
window.MiuinHost.webEnabled = () => route !== 'off';
window.MiuinHost.toggleWeb = () => {
  window.route = route === 'off' ? 'native' : 'off';
  setTimeout(() => window.onMiuinHostResume(), 20);
};
window.__mockModelHandler = id => {
  const response = {text:'测试回复 ' + route, toolCalls:[]};
  if (route === 'native') {
    response.sources = [{url:'https://example.org/guide', title:'Example source'}];
    response.serverWeb = {search:1,fetch:1,failed:0};
  }
  setTimeout(() => window.onMiuinModelEvent(id,{type:'done', response}), 25);
};
"""

def run(browser):
    page = browser.new_page(viewport={'width': 390, 'height': 844})
    page.set_default_timeout(5000)
    errors = []
    page.on('pageerror', lambda error: errors.append(str(error)))
    page.route('**/*', lambda route: route.abort())
    page.route(f'{BASE_URL}/**', make_route_handler(use_shims=False))
    page.add_init_script(install_mock_host_script(initial_model={
        'ready': True, 'enabled': True, 'hasKey': True,
        'model': 'deepseek-flash', 'host': 'api.deepseek.com'
    }) + HOST)
    page.goto(f'{BASE_URL}/index.html', wait_until='networkidle')
    for idx, mode in enumerate(('native','off','ask')):
        if mode == 'off':
            page.click('#webIndicatorBtn')
        if mode == 'ask':
            page.evaluate("window.route='ask'; window.onMiuinHostResume()")
        page.wait_for_timeout(300)
        page.fill('#chatInput', 'test question ' + mode)
        page.click('#sendBtn')
        page.get_by_text('测试回复 ' + mode, exact=True).first.wait_for()
        req = page.evaluate('window.__hostCalls.modelAsk.at(-1).req')
        assert ('DeepSeek 服务端' in req['messages'][0]['content']) == (mode == 'native'), mode
        assert ('web_search' in [t['name'] for t in req['tools']]) == (mode == 'ask'), mode
        assert any(m['content']=='test question native' for m in req['messages']), mode
        if idx == 0:
            page.get_by_text('Example source', exact=True).first.wait_for()
    assert not errors, errors
    page.close()

if __name__ == '__main__':
    with sync_playwright() as p:
        with p.chromium.launch(headless=True, executable_path=find_browser_executable()) as browser:
            run(browser)
    print('PASS native -> off -> client in one chat with source rendering')
