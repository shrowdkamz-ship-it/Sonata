// Sonata service worker: network first, cached copy when offline.
const CACHE='sonata-v2';
const CORE=['./','index.html','manifest.json','icons/icon-192.png','icons/icon-512.png','icons/favicon.svg','vendor/jsmediatags.min.js','vendor/plus-jakarta-sans-latin-500-normal.woff2','vendor/plus-jakarta-sans-latin-700-normal.woff2','vendor/plus-jakarta-sans-latin-800-normal.woff2'];
self.addEventListener('install',e=>{e.waitUntil(caches.open(CACHE).then(c=>c.addAll(CORE)));self.skipWaiting()});
self.addEventListener('activate',e=>{e.waitUntil(caches.keys().then(ks=>Promise.all(ks.filter(k=>k!==CACHE).map(k=>caches.delete(k)))).then(()=>clients.claim()))});
self.addEventListener('fetch',e=>{const r=e.request;if(r.method!=='GET'||!/^https?:/.test(r.url)||r.url.includes('lrclib.net'))return;
 e.respondWith(fetch(r).then(res=>{if(res.ok||res.type==='opaque'){const k=res.clone();caches.open(CACHE).then(c=>c.put(r,k))}return res}).catch(()=>caches.match(r).then(m=>m||caches.match('index.html'))))});
