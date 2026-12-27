package app.roam.pocket;

/**
 * Every JavaScript string the Android shell evaluates in WebViews lives here
 * (pure Java, no Android imports) so host tests and CI can syntax-check the
 * exact code with Node before it ever reaches a device. A broken quote in one
 * selector previously made the whole Pi probe a SyntaxError.
 */
public final class InstantScripts {
    private InstantScripts() {}

    public static String helperJs() {
        return "(function(){"
                + "if(window.__roamShellHelperInstalled)return;"
                + "window.__roamShellHelperInstalled=true;"
                + "var b=window.__RoamBridge;var pending={};var seq=0;"
                + "function call(method,params){return new Promise(function(resolve,reject){"
                + "if(!b){reject(new Error('bridge unavailable'));return;}"
                + "var id='r'+(++seq)+'-'+Date.now();"
                + "pending[id]={resolve:resolve,reject:reject,timer:setTimeout(function(){delete pending[id];reject(new Error('bridge timeout'));},3000)};"
                + "try{b.postMessage(JSON.stringify({id:id,method:method,params:params||{}}));}"
                + "catch(e){clearTimeout(pending[id].timer);delete pending[id];reject(e);}"
                + "});}"
                + "if(b){b.onmessage=function(event){try{var m=JSON.parse(event.data);"
                + "var p=m&&m.id&&pending[m.id];if(!p)return;"
                + "clearTimeout(p.timer);delete pending[m.id];"
                + "if(m.ok)p.resolve(m);else p.reject(new Error(m.error||'bridge error'));}catch(e){}};}"
                + "if(!window.__roamCodingClickHook){window.__roamCodingClickHook=true;"
                + "document.addEventListener('pointerdown',function(ev){try{var t=ev.target;if(!t||!t.closest)return;"
                + "if(t.closest('[data-roam-open-programming]')||t.closest('[data-roam-app=\"pi.coding.app\"]')){call('codingClick',{at:Date.now()});}}catch(e){}},true);}"
                + "window.RoamAndroid={getStatus:function(){return call('getStatus');},getStatusSync:function(){return window.__ROAM_STATUS__||null;},"
                + "getStartupMetricsSettings:function(){return call('getStartupMetricsSettings');},"
                + "setStartupMetricsConsent:function(enabled){return call('setStartupMetricsConsent',{enabled:!!enabled});}};"
                + "window.RoamIcon={setIcon:function(name){"
                + "if(name!=='roam'&&name!=='orange'&&name!=='blue')return;"
                + "try{if(b)b.postMessage(JSON.stringify({id:'icon-'+Date.now(),method:'setIcon',params:{name:name}}));}catch(e){}"
                + "}};"
                + "})();";
    }

    /** Pi page probe: desktop ready, version, state hash, current page, AI status, coding input/send readiness. */
    public static String piProbeJs() {
        return "(function(){try{"
                + "var h=document.documentElement;"
                + "var d=!!(h&&h.getAttribute('data-roam-desktop')==='ready');"
                + "var l=document.querySelector('[data-roam-launcher]');"
                + "var p=d&&!!l&&l.getAttribute('data-ready')==='true';"
                + "var v=h?(h.getAttribute('data-roam-version')||''):'';"
                + "var hash=h?(h.getAttribute('data-roam-state-hash')||''):'';"
                + "var pg=l?parseInt(l.getAttribute('data-roam-current-page')||'0',10)||0:0;"
                + "var ai='idle';try{var s=window.RoamDesktop&&window.RoamDesktop.getState?window.RoamDesktop.getState():null;if(s&&s.aiStatus&&s.aiStatus.kind)ai=s.aiStatus.kind;}catch(e){}"
                + "var c=!!document.querySelector('[data-coding-app]:not([hidden])');"
                + "var ed=document.querySelector('[data-coding-start] [contenteditable=\"true\"],[data-composer-field] [contenteditable=\"true\"]');"
                + "var inp=false;if(ed){var r=ed.getBoundingClientRect();var cs=getComputedStyle(ed);inp=r.width>0&&r.height>0&&cs.visibility!=='hidden'&&cs.display!=='none'&&ed.isContentEditable&&ed.getAttribute('contenteditable')!=='false'&&ed.getAttribute('aria-disabled')!=='true';}"
                + "var send=!!(h&&h.getAttribute('data-roam-coding-send-ready')==='true');"
                + "return JSON.stringify({d:d,p:p,v:v,h:hash,pg:pg,ai:ai,c:c,inp:inp,send:send});"
                + "}catch(e){return '';}})()";
    }

    public static String instantProbeJs() {
        return "(function(){try{"
                + "var l=document.querySelector('[data-roam-launcher]');"
                + "var h=document.documentElement;"
                + "var r=!!(l&&l.getAttribute('data-ready')==='true');"
                + "var idle=h?(h.getAttribute('data-roam-instant-idle')!=='false'&&h.getAttribute('data-roam-instant-idle')!=='0'):true;"
                + "var hd=!!document.querySelector('[data-roam-instant-handoff]');"
                + "var pg=l?parseInt(l.getAttribute('data-roam-current-page')||'0',10)||0:0;"
                + "return JSON.stringify({r:r,idle:idle&&!hd,page:pg,hd:hd});"
                + "}catch(e){return '';}})()";
    }

    public static String signInMarkerJs() {
        return "(function(){try{return !!(window.localStorage&&window.localStorage.getItem('pi.sign-in'));}catch(e){return false;}})()";
    }

    public static String desktopReadyJs() {
        return "(function(){try{"
                + "var h=document.documentElement;"
                + "if(h&&h.getAttribute('data-roam-desktop')==='ready')return true;"
                + "if(document.querySelector('[data-roam-desktop=\"ready\"]'))return true;"
                + "var l=document.querySelector('[data-roam-launcher]');"
                + "if(l&&l.getAttribute('data-ready')==='true')return true;"
                + "return false;}catch(e){return false;}})()";
    }

    public static String dockClickJs() {
        return "(function(){try{"
                + "var el=document.querySelector('[data-roam-dock] [data-roam-dock-field]')||document.querySelector('[data-roam-open-programming]');"
                + "if(!el)return 'none';el.click();return 'ok';"
                + "}catch(e){return 'err';}})()";
    }

    public static String appClickJs(String appId) {
        return "(function(id){try{"
                + "var els=document.querySelectorAll('[data-roam-app]');"
                + "for(var i=0;i<els.length;i++){if(els[i].getAttribute('data-roam-app')===id){els[i].click();return 'ok';}}"
                + "return 'none';}catch(e){return 'err';}})(" + MiniJson.stringify(appId == null ? "" : appId) + ")";
    }

    public static String codingFallbackJs() {
        return "(function(){try{location.href='/?app=pi.coding.app';}catch(e){}})()";
    }

    public static String appFallbackJs(String appId) {
        return "(function(id){try{location.href='/?app='+encodeURIComponent(id);}catch(e){}})("
                + MiniJson.stringify(appId == null ? "" : appId) + ")";
    }

    public static String alignPageJs(int targetPage) {
        return "(function(i){try{var ds=document.querySelectorAll('.rl-dot');if(!ds||ds.length===0)return 'none';"
                + "var k=Math.max(0,Math.min(i,ds.length-1));var d=ds[k];if(!d)return 'none';d.click();return 'ok';"
                + "}catch(e){return 'err';}})(" + Math.max(0, targetPage) + ")";
    }

    public static String readPageJs() {
        return "(function(){try{var l=document.querySelector('[data-roam-launcher]');if(!l)return '';"
                + "return l.getAttribute('data-roam-current-page')||'';}catch(e){return '';}})()";
    }

    public static String promptRectsJs() {
        return "(function(){try{"
                + "var q=function(s){var e=document.querySelector(s);if(!e)return null;var r=e.getBoundingClientRect();return [r.top,r.bottom,r.left,r.right];};"
                + "var l=document.querySelector('[data-roam-launcher]');"
                + "var grid=q('[data-roam-launcher] .rl-page.is-current .rl-grid')||q('[data-roam-launcher] .rl-grid');"
                + "return JSON.stringify({w:window.innerWidth||0,h:window.innerHeight||0,"
                + "head:q('[data-roam-launcher] .rl-head-a'),look:q('[data-roam-launcher] .rl-look'),"
                + "grid:grid,dots:q('[data-roam-launcher] .rl-dots'),dock:q('[data-roam-dock]')});"
                + "}catch(e){return '';}})()";
    }

    public static String promptYieldOnJs() {
        return "(function(){try{"
                + "if(window.__roamPromptYieldFn)document.removeEventListener('pointerdown',window.__roamPromptYieldFn,true);"
                + "window.__roamPromptYieldFn=function(){try{if(window.__RoamInstantNative&&window.__RoamInstantNative.postMessage){"
                + "window.__RoamInstantNative.postMessage(JSON.stringify({method:'promptYield',params:{}}));}}catch(e){}};"
                + "document.addEventListener('pointerdown',window.__roamPromptYieldFn,true);"
                + "}catch(e){}})()";
    }

    public static String promptYieldOffJs() {
        return "(function(){try{if(window.__roamPromptYieldFn){"
                + "document.removeEventListener('pointerdown',window.__roamPromptYieldFn,true);window.__roamPromptYieldFn=null;"
                + "}}catch(e){}})()";
    }

    public static String piBackJs() {
        return "(function(){try{"
                + "if(window.RoamHome&&typeof window.RoamHome.handleBack==='function'&&window.RoamHome.handleBack())return true;"
                + "if(window.RoamDesktop&&typeof window.RoamDesktop.handleBack==='function'&&window.RoamDesktop.handleBack())return true;"
                + "var sheet=document.querySelector('.rl-sheet-layer,[data-rl-sheet],[data-roam-sheet]:not([data-roam-sheet=\"closed\"])');"
                + "if(sheet){window.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',bubbles:true}));return true;}"
                + "return false;}catch(e){return false;}})()";
    }

    public static String instantBackJs() {
        return "(function(){try{"
                + "var c=document.querySelector('[data-roam-instant-handoff-cancel]');"
                + "if(c){c.click();return true;}"
                + "if(window.RoamHome&&typeof window.RoamHome.handleBack==='function'&&window.RoamHome.handleBack())return true;"
                + "if(window.RoamDesktop&&typeof window.RoamDesktop.handleBack==='function'&&window.RoamDesktop.handleBack())return true;"
                + "return false;}catch(e){return false;}})()";
    }

    public static String statusPushJs(String statusJson) {
        return "(function(){var s=" + statusJson + ";window.__ROAM_STATUS__=s;"
                + "try{window.dispatchEvent(new CustomEvent('roamstatus',{detail:s}));}catch(e){}"
                + "})();";
    }

    public static String safeAreaJs(String top, String bottom, String left, String right) {
        return LocalWebScripts.safeAreaJs(top, bottom, left, right);
    }

    public static String instantReceiveCallJs(String payloadJson) {
        return "(function(){try{if(window.__roamInstantReceive)window.__roamInstantReceive("
                + MiniJson.stringify(payloadJson) + ");}catch(e){}})()";
    }
}
