/* roam-legacy-webview-v1 */
import { transform as lowerRoamJS, transformSync as lowerRoamInline } from 'esbuild';
import { createHash as legacyDigest } from 'node:crypto';
import { readFile as legacyRead, writeFile as legacyWrite, mkdir as legacyMkdir, rename as legacyRename } from 'node:fs/promises';
const legacyChrome = req => {const match=/Chrom(?:e|ium)\/(\d+)/.exec(req.headers.get('user-agent')||'');return !!match && Number(match[1])<120};
const legacyOptions={target:'chrome74',minifyWhitespace:true,legalComments:'inline',charset:'utf8',logLevel:'silent'};
const legacyShim=__SHIM__;
function legacyHtml(req,body){
 if(!legacyChrome(req))return body;
 if(req.path.startsWith('/_pi-roam/sign-in/'))return body.replace(/(<script nonce="[^"]+">)([\s\S]*?)(<\/script>)/g,(_,open,js,close)=>open+lowerRoamInline(js,legacyOptions).code+close);
 if(!body.includes('globalThis.chordPage='))return body;
 return body.replace(/(<script nonce="[^"]+">)/,(_,open)=>open+legacyShim+';\n').replace(/(\b(?:src|href)="\/_chord\/web\/[^"?]+\.(?:js|css))"/g,'$1?wv=11"').replace(/^run\((\[.*\])\);$/gm,(_,texts)=>'run('+JSON.stringify(JSON.parse(texts).map(t=>lowerRoamInline(t,legacyOptions).code)).replaceAll('<','\\u003c')+');');
}
async function legacyFile(req,building){
 const old=legacyChrome(req)&&/\.(js|css)$/.test(req.path);
 const original=await building.file(req.path,old||req.provenance?.kind==='local'?null:req.headers.get('accept-encoding'));
 if(original.kind!=='bytes'||!old)return original;
 const input=await original.read(0,original.size), css=req.path.endsWith('.css');
 const dir=process.env.HOME+'/.pi/roam/cache/webview-11';
 const file=dir+'/'+legacyDigest('sha256').update(req.path).update(css?'css3':'js').update(input).digest('hex');
 let bytes;
 try { bytes=await legacyRead(file) } catch {
  bytes=Buffer.from((await lowerRoamJS(input,{...legacyOptions,loader:css?'css':'js'})).code);
  if(css)bytes=Buffer.from(legacyStyle(bytes.toString())+(req.path.includes("/base.")?__FALLBACK__:" "));
  try {await legacyMkdir(dir,{recursive:true});const tmp=file+'.'+process.pid+'.'+Math.random();await legacyWrite(tmp,bytes);await legacyRename(tmp,file)} catch {}
 }
 return {...original,size:bytes.length,read:async(o,n)=>bytes.subarray(o,o+n),headers:{'Cache-Control':'private, max-age=86400',Vary:'User-Agent'}};
}
function legacyStyle(text){
 let depth=0,layers=[];
 return text.replace(/\/\*[\s\S]*?\*\/|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|@layer\b[^;{}]*[;{]|[{}]/g,token=>{
  if(token.startsWith('@layer')){if(token.endsWith('{'))layers.push(++depth);return ''}
  if(token==='{')depth++;if(token==='}'){const remove=layers[layers.length-1]===depth;depth--;if(remove){layers.pop();return ''}}return token;
 }).replace(/@media not \(min-(width|height):([\d.]+)(px|rem)\)/g,(_,p,n,u)=>'@media (max-'+p+':'+(Number(n)-0.01)+u+')').replace(/(\d)[dsl]v([hw])\b/g,'$1v$2');
}
