package app.roam.pocket;

/**
 * Page scripts injected only into the trusted Pi page (never into an
 * independent local web app's WebView). Pure Java so host tests can check the
 * generated script text.
 */
public final class LocalWebScripts {
    private LocalWebScripts() {}

    /**
     * Sets the real system safe area on the Pi page as CSS px custom properties:
     *   --roam-safe-top, --roam-safe-bottom, --roam-safe-left, --roam-safe-right
     * The page (launcher / coding / chrome CSS) consumes these; the shell does
     * not add its own padding, avoiding double insets. Safe bottom is 0px while
     * the IME is visible because the page viewport already ends at the keyboard.
     */
    public static String safeAreaJs(String top, String bottom, String left, String right) {
        return "(function(){try{var h=document.documentElement;if(!h)return;var s=h.style;if(!s)return;"
                + "s.setProperty('--roam-safe-top'," + JsonUtil.escape(safe(top)) + ");"
                + "s.setProperty('--roam-safe-bottom'," + JsonUtil.escape(safe(bottom)) + ");"
                + "s.setProperty('--roam-safe-left'," + JsonUtil.escape(safe(left)) + ");"
                + "s.setProperty('--roam-safe-right'," + JsonUtil.escape(safe(right)) + ");"
                + "try{window.dispatchEvent(new Event('roam-safe-area'));}catch(e){}"
                + "}catch(e){}})();";
    }

    private static String safe(String cssPx) {
        if (cssPx == null || cssPx.length() == 0) return "0px";
        String number = cssPx.endsWith("px")
                ? cssPx.substring(0, cssPx.length() - 2) : cssPx;
        if (number.length() == 0 || number.length() > 16) return "0px";
        for (int i = 0; i < number.length(); i++) {
            char c = number.charAt(i);
            if (!((c >= '0' && c <= '9') || c == '.')) return "0px";
        }
        return number + "px";
    }

    /**
     * Reports top/bottom edge background tone to the native shell so status
     * bar and navigation bar icons stay readable. It only reads page layout
     * (explicit html[data-roam-system-bars="light|dark" hint, Home wallpaper
     * data/attribute, computed top/bottom background colours, Pi
     * data-color-scheme / prefers-color-scheme fallback). It has no access to
     * anything outside the Pi page and uses only the existing Pi bridge
     * (setSystemBars method, Pi origin + main frame checked natively).
     */
    public static final String BARS_PROBE_JS =
            "(function(){"
            + "if(window.__roamBarsProbeInstalled)return;window.__roamBarsProbeInstalled=true;"
            + "var lastS=null,lastN=null,cache={};"
            + "function parse(c){try{var m=/^rgba?\\(\\s*([0-9.]+)[ ,]+([0-9.]+)[ ,]+([0-9.]+)(?:[ ,\\/]+([0-9.]+))?\\s*\\)$/.exec(c||'');if(!m)return null;return {r:+m[1],g:+m[2],b:+m[3],a:m[4]===undefined?1:+m[4]};}catch(e){return null;}}"
            + "function lum(r,g,b){return (0.2126*r+0.7152*g+0.0722*b)/255;}"
            + "function schemeDark(){try{var h=document.documentElement;var s=h&&h.getAttribute('data-color-scheme');if(s==='dark')return true;if(s==='light')return false;return !!(window.matchMedia&&window.matchMedia('(prefers-color-scheme: dark)').matches);}catch(e){return false;}}"
            + "function explicitTone(){try{var h=document.documentElement;if(!h)return null;var v=h.getAttribute('data-roam-system-bars')||h.getAttribute('data-roam-bars');if(v==='dark')return true;if(v==='light')return false;}catch(e){}return null;}"
            + "function sampleEdge(y){try{var w=window.innerWidth,h=window.innerHeight;if(w<=0||h<=0)return null;var x=Math.max(1,Math.min(w-1,Math.round(w/2)));var yy=Math.max(1,Math.min(h-2,Math.round(y)));var el=document.elementFromPoint(x,yy);var stack=[];while(el&&stack.length<64){stack.push(el);el=el.parentElement;}var r=255,g=255,b=255,a=0;for(var i=stack.length-1;i>=0;i--){var c=parse(getComputedStyle(stack[i]).backgroundColor);if(!c||c.a<=0)continue;var na=c.a+a*(1-c.a);if(na<=0)continue;r=(c.r*c.a+r*a*(1-c.a))/na;g=(c.g*c.a+g*a*(1-c.a))/na;b=(c.b*c.a+b*a*(1-c.a))/na;a=na;}if(a<0.5)return null;return lum(r,g,b)<0.5;}catch(e){return null;}}"
            + "function probeImage(url){try{if(!url)return null;if(Object.prototype.hasOwnProperty.call(cache,url)){var v=cache[url];return v?{top:!!v.top,bottom:!!v.bottom}:null;}cache[url]=null;var img=new Image();img.onload=function(){try{var c=document.createElement('canvas');c.width=2;c.height=2;var x=c.getContext('2d');var w=img.naturalWidth||img.width,h=img.naturalHeight||img.height;if(!w||!h)return;x.drawImage(img,0,0,w,h,0,0,2,2);var d=x.getImageData(0,0,2,2).data;var tr=(d[0]+d[4])/2,tg=(d[1]+d[5])/2,tb=(d[2]+d[6])/2;var br=(d[8]+d[12])/2,bg=(d[9]+d[13])/2,bb=(d[10]+d[14])/2;cache[url]={top:lum(tr,tg,tb)<0.5,bottom:lum(br,bg,bb)<0.5};reportBars();}catch(e){cache[url]={top:false,bottom:false};}};img.onerror=function(){cache[url]={top:false,bottom:false};};img.src=url;}catch(e){}return null;}"
            + "function wallpaperTone(which){try{var h=document.documentElement;if(!h)return null;var w=h.getAttribute('data-roam-wallpaper');if(!w)return null;if(w==='midnight')return true;if(w==='coast'||w==='paper'||w==='theme')return false;if(w==='custom'){var el=document.querySelector('.rl-wall-custom');var bg=el?(el.style.backgroundImage||getComputedStyle(el).backgroundImage):'';var m=/url\\(\\s*[\"']?([^\"')]+)/.exec(bg||'');if(!m)return null;var tones=probeImage(m[1]);if(!tones)return null;return which==='top'?!!tones.top:!!tones.bottom;}return null;}catch(e){return null;}}"
            + "function reportBars(){try{var tone=explicitTone();var s=null,n=null;if(tone!==null){s=tone;n=tone;}else{var wall=null;try{wall=document.documentElement&&document.documentElement.getAttribute('data-roam-wallpaper');}catch(e){}if(wall){var wt=wallpaperTone('top');var wb=wallpaperTone('bottom');var sd=schemeDark();s=wt===null?sd:wt;n=wb===null?sd:wb;}else{s=sampleEdge(1);n=sampleEdge(Math.max(2,window.innerHeight-2));var sd2=schemeDark();if(s===null)s=sd2;if(n===null)n=sd2;}}if(s===lastS&&n===lastN)return;lastS=s;lastN=n;try{if(window.__RoamBridge)window.__RoamBridge.postMessage(JSON.stringify({id:'bars-'+Date.now(),method:'setSystemBars',params:{statusDark:!!s,navDark:!!n}}));}catch(e){}}catch(e){}}"
            + "reportBars();"
            + "try{setInterval(reportBars,1000);}catch(e){}"
            + "try{window.addEventListener('resize',reportBars);window.addEventListener('orientationchange',reportBars);document.addEventListener('visibilitychange',reportBars);}catch(e){}"
            + "try{new MutationObserver(reportBars).observe(document.documentElement,{attributes:true,attributeFilter:['data-color-scheme','data-roam-wallpaper','data-roam-desktop','data-roam-coding-phone','data-roam-system-bars','data-roam-bars','class','style']});}catch(e){}"
            + "try{var mq=window.matchMedia&&window.matchMedia('(prefers-color-scheme: dark)');if(mq){if(mq.addEventListener)mq.addEventListener('change',reportBars);else if(mq.addListener)mq.addListener(reportBars);}}catch(e){}"
            + "})();";
}
