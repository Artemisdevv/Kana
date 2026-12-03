const fs=require('fs'); const {DatabaseSync}=require('node:sqlite');
const dir='tools/';
if(!process.argv[2]) throw Error('Pass a baseline SQLite path; optional second argument is a JSON output path.');
const corp=JSON.parse(fs.readFileSync(dir+'dictionary-benchmark-corpus.json','utf8'));
const paths={baseline:process.argv[2],plus:'app/src/main/assets/dictionary/oewn-2025-plus.sqlite'};
const ends=[['ses','s',0],['xes','x',0],['zes','z',0],['ches','ch',0],['shes','sh',0],['men','man',0],['ies','y',0],['s','',0],['ies','y',1],['es','e',1],['es','',1],['s','',1],['ed','e',1],['ed','',1],['ing','e',1],['ing','',1],['er','',2],['est','',2],['er','e',2],['est','e',2]];
function load(path, modern){
 const db=new DatabaseSync(path,{readOnly:true});
 const term=db.prepare('SELECT senses FROM term WHERE word=?'), sense=db.prepare('SELECT pos,gloss FROM sense WHERE id=?'), exceptions=db.prepare('SELECT lemmas FROM exception WHERE word=?');
 function entry(word,parts=null){const row=term.get(word);if(!row)return null;let a=[];let b=Buffer.from(row.senses);for(let i=0;i<b.length;i+=4){let s=sense.get(b.readInt32LE(i));if(s&&(!parts||parts.has(s.pos)))a.push({pos:s.pos,gloss:s.gloss});}return a.length?{word,senses:a}:null;}
 function lookup(input){let key=input.normalize('NFKC').toLowerCase().replace(/[‘’ʼ]/g,"'").replace(/[‐‑‒–—−]/g,'-');let exact=entry(key);let raw=exceptions.get(key)?.lemmas || '';let found=new Map();for(const line of raw.split('\n')){let [part,word]=line.split('\t');part=Number(part);if(!word||word===key||(!modern&&exact?.senses.some(x=>x.pos===part)))continue;let p=found.get(word)||new Set();p.add(part);found.set(word,p);}let bases=[...found].map(([w,p])=>entry(w,p)).filter(Boolean);if(exact){if(!modern)return [exact,...bases];let known=new Set([exact,...bases].flatMap(e=>e.senses.map(s=>s.pos)));let regular=[];if(!key.includes('.')){let prefix='',last=key;if(key.includes(' ')){let i=key.lastIndexOf(' ');prefix=key.slice(0,i+1);last=key.slice(i+1);}let forms=last.endsWith("'s")?[[last.slice(0,-2),0]]:ends.filter(([s,,p])=>last.endsWith(s)&&last.length-s.length>=2&&(!prefix||p===0)).map(([s,r,p])=>[last.slice(0,-s.length)+r,p]);let grouped=new Map();for(const [w,p] of forms){if(known.has(p))continue;let set=grouped.get(prefix+w)||new Set();set.add(p);grouped.set(prefix+w,set);}regular=[...grouped].map(([w,p])=>entry(w,p)).filter(Boolean);}return [exact,...bases,...regular];}if(bases.length)return bases;if(key.includes('.'))return [];if(key.includes(' ')){if(!modern)return [];const index=key.lastIndexOf(' '), prefix=key.slice(0,index+1), last=key.slice(index+1);let matches=ends.filter(([suffix,,pos])=>pos===0&&last.endsWith(suffix)&&last.length-suffix.length>=2).map(([suffix,replacement])=>entry(prefix+last.slice(0,-suffix.length)+replacement,new Set([0]))).filter(Boolean);return matches;}let candidates=key.endsWith("'s")?[[key.slice(0,-2),0]]:ends.filter(([s])=>key.endsWith(s)&&key.length-s.length>=2).map(([s,r,p])=>[key.slice(0,-s.length)+r,p]);found=new Map();for(const [w,p] of candidates){let set=found.get(w)||new Set();set.add(p);found.set(w,set);}return [...found].map(([w,p])=>entry(w,p)).filter(Boolean);}
 return {db,lookup,entry};
}
const d=Object.fromEntries(Object.entries(paths).map(([k,p])=>[k,load(p,k==='plus')]));let results=[];
for(const [category,words] of Object.entries(corp))for(const word of words){
 let row={category,word};
 for(const [name,source] of Object.entries(d)){
  row[name]=source.lookup(word);
  if(name!=='plus'||row[name].length)continue;
  const key=word.normalize('NFKC').toLowerCase().replace(/[\u2018\u2019\u02bc]/g,"'").replace(/[\u2010-\u2014\u2212]/g,'-');
  const alternate=key.includes('-')&&!key.includes(' ')?key.replaceAll('-',' '):key.includes(' ')&&!key.includes('-')&&key.split(' ').length<=3?key.replaceAll(' ','-'):key;
  if(alternate!==key)row[name]=source.lookup(alternate);
  if(row[name].length)continue;
  if(key.endsWith('like')&&key.length>6&&!key.includes(' ')){
   const base=key.slice(0,-4).replace(/-$/,'');
   if(!base.includes('-')&&base.length>=3&&source.entry(base,new Set([0])))row.fallback={kind:'like',parts:[base]};
  }
  if(!row.fallback){const parts=key.includes(' ')?[]:key.split('-');if(parts.length>=2&&parts.length<=3&&parts.every(p=>/^\p{L}{2,}$/u.test(p)&&source.lookup(p).length))row.fallback={kind:'components',parts};}
 }
 results.push(row);
}
if(process.argv[3])fs.writeFileSync(process.argv[3],JSON.stringify(results,null,2));
for(const name of Object.keys(d))console.log(name,results.filter(x=>x[name].length).length,'/',results.length);
for(const [name,source] of Object.entries(d))source.db.close();

console.log('plus component/suffix fallback',results.filter(x=>x.fallback).length);
