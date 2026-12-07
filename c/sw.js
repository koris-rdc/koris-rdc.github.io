/* Koris Pro — notifications du client (réponse de la boutique) */
self.addEventListener('install',()=>self.skipWaiting());
self.addEventListener('activate',e=>e.waitUntil(self.clients.claim()));
self.addEventListener('push',e=>{let d={};try{d=e.data?e.data.json():{}}catch(_){d={body:e.data&&e.data.text()}}
  e.waitUntil(self.clients.matchAll({type:'window',includeUncontrolled:true}).then(list=>{
    if(list.some(c=>c.visibilityState==='visible'&&c.focused))return;
    return self.registration.showNotification(d.title||'Nouveau message',{body:d.body||'',tag:d.tag||'kp',renotify:true,icon:'/icon-192-v2.png',badge:'/badge-96.png',vibrate:[80,40,80],data:{url:d.url||'/c/'}})}))});
self.addEventListener('notificationclick',e=>{e.notification.close();const url=(e.notification.data&&e.notification.data.url)||'/c/';
  e.waitUntil(self.clients.matchAll({type:'window',includeUncontrolled:true}).then(list=>{
    for(const c of list){if(c.url.includes('/c/')){c.navigate&&c.navigate(url);return c.focus()}}
    return self.clients.openWindow(url)}))});
