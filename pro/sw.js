/* Koris Pro — notifications des nouveaux messages clients */
const CACHE='kp-v1';
self.addEventListener('install',e=>{e.waitUntil(caches.open(CACHE).then(c=>c.addAll(['/pro/','/pro/manifest.webmanifest'])).then(()=>self.skipWaiting()))});
self.addEventListener('activate',e=>{e.waitUntil(caches.keys().then(ks=>Promise.all(ks.filter(k=>k.startsWith('kp-')&&k!==CACHE).map(k=>caches.delete(k)))).then(()=>self.clients.claim()))});
self.addEventListener('fetch',e=>{const r=e.request;if(r.mode!=='navigate')return;
  e.respondWith(fetch(r).then(res=>{if(res.ok){const cp=res.clone();caches.open(CACHE).then(c=>c.put('/pro/',cp))}return res}).catch(()=>caches.match('/pro/')))});
self.addEventListener('push',e=>{let d={};try{d=e.data?e.data.json():{}}catch(_){d={body:e.data&&e.data.text()}}
  e.waitUntil(self.clients.matchAll({type:'window',includeUncontrolled:true}).then(list=>{
    if(list.some(c=>c.visibilityState==='visible'&&c.focused&&c.url.includes('/pro/')))return;
    return self.registration.showNotification(d.title||'Nouveau message client',{body:d.body||'',tag:d.tag||'kp',renotify:true,icon:'/icon-192-v2.png',badge:'/badge-96.png',vibrate:[100,50,100],data:{url:d.url||'/pro/'}})}))});
self.addEventListener('notificationclick',e=>{e.notification.close();const url=(e.notification.data&&e.notification.data.url)||'/pro/';
  e.waitUntil(self.clients.matchAll({type:'window',includeUncontrolled:true}).then(list=>{
    for(const c of list){if(c.url.includes('/pro/')){c.postMessage({open:url});return c.focus()}}
    return self.clients.openWindow(url)}))});
