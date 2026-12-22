// node overlay.js <overlay page folder> <data folder> <out folder> [channel]
const { chromium } = require(process.env.PLAYWRIGHT || 'playwright');
const fs = require('fs'), path = require('path'), http = require('http');
const [pageDir, dataDir, outDir, channel] = process.argv.slice(2);
const types = { html: 'text/html', css: 'text/css', js: 'text/javascript' };
(async () => {
    let state = '';
    const server = http.createServer((q, r) => {
        const p = q.url.split('?')[0];
        if (p === '/overlay/events') { r.writeHead(200, { 'Content-Type': 'text/event-stream; charset=utf-8' }); r.write('event: page\ndata: 1\n\n'); r.write(`data: ${state}\n\n`); return; }
        const f = p === '/overlay' ? 'overlay.html' : path.basename(p);
        r.writeHead(200, { 'Content-Type': types[f.split('.').pop()] + '; charset=utf-8' }); r.end(fs.readFileSync(path.join(pageDir, f)));
    });
    await new Promise((ok) => server.listen(0, '127.0.0.1', ok));
    const url = `http://127.0.0.1:${server.address().port}/overlay`;
    const browser = await chromium.launch(channel ? { channel } : {});
    const sizes = { compact: [480, 120], large: [440, 640] };
    for (const lang of ['nl', 'en']) for (const [layout, [width, height]] of Object.entries(sizes)) {
        state = fs.readFileSync(path.join(dataDir, `${layout}-${lang}.json`), 'utf8');
        state = JSON.stringify({ ...JSON.parse(state), song: { ...JSON.parse(state).song, sampledAtEpochMs: Date.now() } });
        const page = await browser.newPage({ viewport: { width, height }, deviceScaleFactor: 2 });
        await page.route('https://i.scdn.co/image/*', (r) => r.fulfill({ contentType: 'image/png', body: fs.readFileSync(path.join(dataDir, path.basename(new URL(r.request().url()).pathname) + '.png')) }));
        await page.goto(url);
        await page.waitForTimeout(2500);
        const dir = path.join(outDir, lang); fs.mkdirSync(dir, { recursive: true });
        await page.screenshot({ path: path.join(dir, `overlay-${layout}.png`), omitBackground: true });
        console.log(lang, layout, await page.evaluate(() => getComputedStyle(document.body).fontFamily), await page.evaluate(() => document.fonts.check('12px "Segoe UI"')));
        await page.close();
    }
    await browser.close(); server.close(); process.exit(0);
})();
