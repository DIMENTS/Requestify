// Same page, old and new CSS: where each element stands, and a picture of both.
const { chromium } = require(process.env.PLAYWRIGHT); const fs=require('fs'),path=require('path'),http=require('http');
const [oldDir,newDir,cases,out,font]=process.argv.slice(2); const types={html:'text/html',css:'text/css',js:'text/javascript'};
(async()=>{ const browser=await chromium.launch({ channel: 'msedge' }); fs.mkdirSync(out,{recursive:true}); let bad=0;
 const files=fs.readdirSync(cases).filter(f=>f.startsWith('case-'));
 await Promise.all(files.map(async f=>{ const boxes=[];
  for(const [name,dir] of [['old',oldDir],['new',newDir]]){
   const d=JSON.parse(fs.readFileSync(path.join(cases,f))); d.song.sampledAtEpochMs=Date.now();
   const server=http.createServer((q,r)=>{const p=q.url.split('?')[0]; if(p==='/overlay/events'){r.writeHead(200,{'Content-Type':'text/event-stream; charset=utf-8'});r.write('event: page\ndata: 1\n\n');r.write(`data: ${JSON.stringify(d)}\n\n`);return;}
    const n=p==='/overlay'?'overlay.html':path.basename(p); let b=fs.readFileSync(path.join(dir,n),'utf8'); if(n==='overlay.css'&&font) b=b.replace('"Segoe UI Variable Text", "Segoe UI"',`"${font}"`); r.writeHead(200,{'Content-Type':types[n.split('.').pop()]+'; charset=utf-8'});r.end(b);});
   await new Promise(ok=>server.listen(0,'127.0.0.1',ok));
   const [w,h]=f.includes('compact')?[480,120]:[440,640];
   const page=await browser.newPage({viewport:{width:w,height:h},deviceScaleFactor:3}); await page.route('https://i.scdn.co/**',r=>r.abort());
   await page.goto(`http://127.0.0.1:${server.address().port}/overlay`); await page.waitForTimeout(2500);
   boxes.push(await page.evaluate(()=>[...document.querySelectorAll('#card, #card *')].filter(e=>!e.closest('svg')).map(e=>{const r=e.getBoundingClientRect(),s=getComputedStyle(e);return [e.className||e.id||e.tagName,+r.top.toFixed(2),+(r.bottom-parseFloat(s.paddingBottom||0)*(/title|artist|name/.test(e.className)?1:0)).toFixed(2)]})));
   await page.screenshot({path:path.join(out,f.replace('case-','').replace('.json','')+'-'+name+'.png')}); server.closeAllConnections(); server.close(); }
  const diff=boxes[0].map((b,i)=>[b,boxes[1][i]]).filter(([a,b])=>!b||Math.abs(a[1]-b[1])>.05||Math.abs(a[2]-b[2])>.05); bad+=diff.length;
  console.log(f,boxes[0].length,'elements, moved:',diff.length,JSON.stringify(diff.slice(0,3))); }));
 console.log('moved in all:',bad); await browser.close(); process.exit(0); })();
