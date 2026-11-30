import assert from 'node:assert/strict';
import {readFileSync, mkdirSync, writeFileSync} from 'node:fs';
import {createCollection,openCollection,provisionAccount,grantDirect,revokeDirect,prefixOf,captureWorkflow,expectFieldError} from './portal-helpers.mjs';
import {issueDavCredential} from './dav-credentials.mjs';
import {call} from './transport.mjs';

const series='BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//BusyStack portal qualification//EN\r\nBEGIN:VTIMEZONE\r\nTZID:Fixture/Fixed\r\nBEGIN:STANDARD\r\nDTSTART:19700101T000000\r\nTZOFFSETFROM:+0200\r\nTZOFFSETTO:+0200\r\nEND:STANDARD\r\nEND:VTIMEZONE\r\nBEGIN:VEVENT\r\nUID:portal-series\r\nDTSTAMP:20261101T000000Z\r\nDTSTART;TZID=Fixture/Fixed:20261102T090000\r\nDURATION:P1D\r\nRRULE:FREQ=DAILY;COUNT=3\r\nSUMMARY:Family time\r\nX-PRIVATE:preserve\r\nEND:VEVENT\r\nBEGIN:VEVENT\r\nUID:portal-series\r\nDTSTAMP:20261101T000000Z\r\nRECURRENCE-ID;TZID=Fixture/Fixed:20261103T090000\r\nDTSTART;TZID=Fixture/Fixed:20261103T110000\r\nSUMMARY:Moved occurrence\r\nEND:VEVENT\r\nBEGIN:VEVENT\r\nUID:portal-second\r\nDTSTAMP:20261101T000000Z\r\nDTSTART:20261105T090000Z\r\nSUMMARY:Second event\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n';
async function importFile(page,base,id,content) {
  await page.goto(base+'/portability?destination='+id);
  const form=page.locator('form').filter({has:page.locator(`input[name=destination][value="${id}"]`)});
  await form.locator('input[type=file]').setInputFiles({name:'../../untrusted.ics',mimeType:'text/calendar',buffer:Buffer.from(content)});
  await Promise.all([page.waitForURL(/\/portability\/import\/[a-f0-9-]{36}$/i),form.getByRole('button',{name:'Validate and preview import',exact:true}).click()]);
  await page.getByRole('heading',{name:'Review your import',exact:true}).waitFor();
}
async function confirmImport(page,base) {
  const form=page.locator('form').filter({has:page.getByRole('button',{name:'Confirm import',exact:true})});
  await form.locator('input[name=confirmed]').check();
  await Promise.all([page.waitForURL(/\/portability\/import\/[a-f0-9-]{36}$/i),form.getByRole('button',{name:'Confirm import',exact:true}).click()]);
  await page.getByRole('heading',{name:'Import results',exact:true}).waitFor();
}
async function resourceUrls(page,base,address,encoded) {
  const response=await call(base,new URL(address).pathname.slice(prefixOf(base).length),{method:'PROPFIND',headers:{Authorization:'Basic '+encoded,Depth:'1'},body:'<D:propfind xmlns:D="DAV:"><D:prop><D:getetag/></D:prop></D:propfind>'});
  assert.equal(response.status,207);
  return page.evaluate(xml=>[...new DOMParser().parseFromString(xml,'application/xml').getElementsByTagNameNS('DAV:','response')].map(r=>r.getElementsByTagNameNS('DAV:','href')[0].textContent).filter(h=>!h.endsWith('/')),response.body);
}
export async function qualifyPersonalPortal(page,base,privateValues,username,suffix='local') {
  const name='Portal events '+suffix;
  await page.goto(base+'/collections/new');
  const create=page.locator('form').filter({has:page.getByRole('button',{name:/^Create (calendar|task list|journal)$/})});
  await create.locator('[name=name]').fill(name); await create.locator('[name=description]').fill('Retain description'); await create.locator('[name=color]').fill('invalid');
  await expectFieldError(page,create,'color',400,'collection-create');
  assert.equal(await create.locator('[name=name]').inputValue(),name);
  assert.equal(await create.locator('[name=description]').inputValue(),'Retain description');
  await create.locator('[name=color]').fill('#123456');
  await Promise.all([page.waitForURL(/\/collections\/[a-f0-9-]{36}$/i),create.getByRole('button',{name:/^Create (calendar|task list|journal)$/}).click()]);
  const id=new URL(page.url()).pathname.split('/').at(-1);
  const originalAddress=await page.locator('#collection-address').inputValue();
  const edit=page.locator('form').filter({has:page.getByRole('button',{name:'Save details',exact:true})});
  await edit.locator('input[name=name]').fill('');
  await expectFieldError(page,edit,'name',400,'collection-edit');
  await edit.locator('input[name=name]').fill(name+' renamed');
  await edit.locator('textarea[name=description]').fill('<img src=x onerror=alert(1)> family description');
  await edit.locator('input[name=color]').fill('#126A5EFF');
  await Promise.all([page.waitForURL(base+'/collections/'+id),edit.getByRole('button',{name:'Save details',exact:true}).click()]);
  assert.equal(await page.locator('#collection-address').inputValue(),originalAddress);
  assert.equal(await page.locator('img[src=x]').count(),0);
  await page.getByText('There are no events to export yet.', {exact:false}).waitFor();
  assert.equal(await page.getByRole('link',{name:'Export events (.ics)',exact:true}).count(),0);
  await page.goto(base+'/portability?destination='+id);
  const upload=page.locator('form').filter({has:page.locator(`input[name=destination][value="${id}"]`)});
  await upload.locator('[name=file]').setInputFiles({name:'invalid.ics',mimeType:'text/calendar',buffer:Buffer.from('not iCalendar')});
  await expectFieldError(page,upload,'file',400,'import-file');
  await importFile(page,base,id,series);
  const confirmation=page.locator('form').filter({has:page.getByRole('button',{name:'Confirm import',exact:true})});
  await expectFieldError(page,confirmation,'confirmed',400,'import-confirm');
  await captureWorkflow(page,'import-preview');
  assert.equal(await page.getByRole('cell',{name:'Ready',exact:true}).count(),2);
  await confirmImport(page,base);
  await captureWorkflow(page,'import-results');
  assert.equal(await page.getByRole('cell',{name:'Imported',exact:true}).count(),2);
  await page.goto(base+'/security/credentials/new');
  const credential=page.locator('form').filter({has:page.getByRole('button',{name:'Create application password',exact:true})});
  await credential.locator('[name=label]').fill('Retain device'); await credential.locator('[name=days]').fill('366');
  await expectFieldError(page,credential,'days',400,'credential-create');
  assert.equal(await credential.locator('[name=label]').inputValue(),'Retain device');
  const device=await issueDavCredential(page,base,privateValues,'Portal round trip '+suffix,username);
  const urls=await resourceUrls(page,base,originalAddress,device.encoded);assert.equal(urls.length,2);
  const originalBodies=[];
  for(const url of urls) {
    const response=await call(base,new URL(url,base).pathname.slice(prefixOf(base).length),{headers:{Authorization:'Basic '+device.encoded}});
    assert.equal(response.status,200);originalBodies.push(response.body);
  }
  const recurring=originalBodies.find(s=>s.includes('UID:portal-series'));
  assert.ok(recurring.includes('RECURRENCE-ID;TZID=Fixture/Fixed:20261103T090000'));
  assert.ok(recurring.includes('DURATION:P1D'));assert.ok(recurring.includes('X-PRIVATE:preserve'));
  await page.goto(base+'/collections/'+id);
  const downloadPromise=page.waitForEvent('download');
  await page.getByRole('link',{name:/^Export (events|tasks|journal entries) \(\.ics\)$/}).click();
  const download=await downloadPromise;
  const exported=readFileSync(await download.path());
  assert.equal(download.suggestedFilename(),'busystack-collection.ics');
  const document=exported.toString();
  assert.equal(document.split('BEGIN:VCALENDAR\r\n').length-1,1);
  assert.equal(document.split('BEGIN:VTIMEZONE\r\n').length-1,1);
  assert.equal(document.split('BEGIN:VEVENT\r\n').length-1,3);
  assert.ok(document.endsWith('END:VCALENDAR\r\n'));
  for(const body of originalBodies) {
    for(const component of body.matchAll(/BEGIN:(VEVENT|VTIMEZONE)\r\n[\s\S]*?END:\1\r\n/g))
      assert.ok(document.includes(component[0]),'Export must preserve every original component byte');
  }
  const destination=await createCollection(page,base,'Portal migrated '+suffix,'VEVENT');
  const destinationAddress=await page.locator('#collection-address').inputValue();
  await importFile(page,base,destination,exported);await confirmImport(page,base);
  const newUrls=await resourceUrls(page,base,destinationAddress,device.encoded);assert.equal(newUrls.length,2);
  const migrated=[];
  for(const url of newUrls) migrated.push((await call(base,new URL(url,base).pathname.slice(prefixOf(base).length),{headers:{Authorization:'Basic '+device.encoded}})).body);
  assert.deepEqual(migrated.sort(),originalBodies.sort());
  await importFile(page,base,destination,exported);
  assert.equal(await page.getByRole('cell',{name:'Skipped',exact:true}).count(),2);
  await captureWorkflow(page,'import-duplicate');
  await page.getByRole('button',{name:'Discard preview',exact:true}).click();
  await importFile(page,base,destination,Buffer.from(exported.toString().replace('SUMMARY:Family time','SUMMARY:Conflicting edit')));
  assert.equal(await page.getByRole('cell',{name:'Conflicting',exact:true}).count(),1);
  await captureWorkflow(page,'import-conflict');
  await page.getByRole('button',{name:'Discard preview',exact:true}).click();
  const deniedUpload=await page.evaluate(async target=>{
    const response=await fetch(target,{method:'POST',body:new FormData()});return response.status;
  },prefixOf(base)+'/portability/preview');
  assert.equal(deniedUpload,403);
  await page.goto(base+'/collections/'+destination+'/delete');
  await captureWorkflow(page,'delete-confirmation');
  const withoutConfirmation=await page.evaluate(async ()=>{
    const form=document.querySelector('main form');const data=new URLSearchParams(new FormData(form));data.delete('confirmed');
    return (await fetch(form.action,{method:'POST',body:data})).status;
  });
  assert.equal(withoutConfirmation,400);
  await page.getByRole('checkbox').check();
  await Promise.all([page.waitForURL(base+'/collections'),page.getByRole('button',{name:'Delete collection permanently',exact:true}).click()]);
  assert.ok([403,404].includes((await call(base,new URL(destinationAddress).pathname.slice(prefixOf(base).length),{method:'PROPFIND',headers:{Authorization:'Basic '+device.encoded,Depth:'0'},body:'<D:propfind xmlns:D="DAV:"><D:allprop/></D:propfind>'})).status));
  console.log('PORTAL_COLLECTION_METADATA_IMPORT_EXPORT_ROUNDTRIP_CONFLICTS_AND_CONFIRMED_DELETE_PASSED '+suffix);
  await qualifyJournalPortal(page,base,device.encoded,suffix);
  await page.goto(base+'/connections?client=gnome');
  const serverAddress=await page.locator('#server-address').inputValue();
  const gnomeAddress=await page.locator('#gnome-address').inputValue();
  return {id,address:originalAddress,serverAddress,gnomeAddress,device,name:name+' renamed'};
}

async function qualifyJournalPortal(page,base,credential,suffix) {
  const name='Portal journal '+suffix;
  const id=await createCollection(page,base,name,'VJOURNAL');
  const address=await page.locator('#collection-address').inputValue();
  const edit=page.locator('form').filter({has:page.getByRole('button',{name:'Save details',exact:true})});
  await edit.locator('input[name=name]').fill(name+' renamed');
  await Promise.all([page.waitForURL(base+'/collections/'+id),edit.getByRole('button',{name:'Save details',exact:true}).click()]);
  await page.getByRole('heading',{name:name+' renamed',exact:true}).waitFor();
  assert.equal(await page.locator('#collection-address').inputValue(),address);
  const envelope=['BEGIN:VCALENDAR','VERSION:2.0','PRODID:-//BusyStack//Portal journal fixture//EN'];
  const component=['BEGIN:VJOURNAL','UID:portal-journal','DTSTAMP:20261126T000000Z',
    'DTSTART;VALUE=DATE:20261126','RRULE:FREQ=DAILY;COUNT=2','STATUS:DRAFT',
    'DESCRIPTION;LANGUAGE=en:First block','DESCRIPTION;LANGUAGE=fr:Deuxième bloc',
    'X-JOURNAL;X-PARAM=kept:opaque','END:VJOURNAL'].join('\r\n');
  const detached=['BEGIN:VJOURNAL','UID:portal-journal','DTSTAMP:20261126T000000Z',
    'RECURRENCE-ID;VALUE=DATE:20261127','DTSTART;VALUE=DATE:20261128','STATUS:FINAL',
    'DESCRIPTION:Moved occurrence','END:VJOURNAL'].join('\r\n');
  const input=[...envelope,component,detached,'END:VCALENDAR',''].join('\r\n');
  await importFile(page,base,id,input);
  assert.equal(await page.getByRole('cell',{name:'Ready',exact:true}).count(),1);
  await confirmImport(page,base);
  assert.equal(await page.getByRole('cell',{name:'Imported',exact:true}).count(),1);
  const urls=await resourceUrls(page,base,address,credential);
  assert.equal(urls.length,1);
  const path=new URL(urls[0],base).pathname.slice(prefixOf(base).length);
  const raw=await call(base,path,{headers:{Authorization:'Basic '+credential}});
  assert.equal(raw.status,200);
  assert.ok(raw.body.includes(component));
  assert.ok(raw.body.includes(detached));
  await page.goto(base+'/collections/'+id);
  const downloadPromise=page.waitForEvent('download');
  await page.getByRole('link',{name:/^Export (events|tasks|journal entries) \(\.ics\)$/}).click();
  const exported=readFileSync(await (await downloadPromise).path(),'utf8');
  assert.ok(exported.includes(component));
  assert.ok(exported.includes(detached));
  await page.goto(base+'/collections/'+id+'/delete');
  await page.getByRole('checkbox').check();
  await Promise.all([page.waitForURL(base+'/collections'),page.getByRole('button',{name:'Delete collection permanently',exact:true}).click()]);
  assert.ok([403,404].includes((await call(base,path,{headers:{Authorization:'Basic '+credential}})).status));
  console.log('PORTAL_JOURNAL_CREATE_RENAME_IMPORT_EXPORT_AND_DELETE_PASSED '+suffix);
}

export async function qualifyPortalPresentation(page,base,collection,administrator=true,suffix='local') {
  const output=process.env.BUSYSTACK_PORTAL_EVIDENCE;
  if(output) mkdirSync(output,{recursive:true});
  const pages=['/','/collections','/collections/new','/collections/'+collection.id,'/collections/'+collection.id+'/sharing','/connections','/security','/security/credentials','/security/passkeys','/security/sessions','/security/recovery','/security/password','/oauth-grants','/portability','/login'];
  if(administrator) pages.push('/admin','/admin/accounts','/admin/accounts/new','/admin/groups','/admin/audit','/admin/diagnostics','/admin/oauth-clients');
  pages.push('/collections?scope=shared');
  const visits=pages.map(path=>[path,200]);
  visits.push(['/collections?page=-1',400],['/missing-portal-page',404],['/portability/preview',403,'POST']);
  if(!administrator) visits.push(['/admin',403]);
  const unexpected=[];
  const observe=request=>{if(!request.url().startsWith(base+'/') && !request.url().startsWith('data:')) unexpected.push(new URL(request.url()).origin);};
  page.on('request',observe);
  try {
    for(const viewport of [{width:1280,height:900},{width:390,height:844},{width:320,height:844}]) {
      await page.setViewportSize(viewport);
      for(const [path,status,method] of visits) {
        const response=method==='POST'
          ? (await Promise.all([page.waitForNavigation(),page.evaluate(target=>{
              const form=document.createElement('form');form.method='POST';form.action=target;
              document.body.append(form);form.submit();
            },base+path)]))[0]
          : await page.goto(base+path);
        assert.equal(response.status(),status,path);
        assert.equal(await page.locator('main h1').count(),1,path+' must have one primary heading');
        assert.equal(await page.locator('link[rel=stylesheet]').count(),1);
        assert.ok(await page.evaluate(()=>getComputedStyle(document.body).backgroundColor!=='rgba(0, 0, 0, 0)'),path+' must be styled');
        if(output) {
          const filename=path.replaceAll('/','_').replaceAll('?','_');
          await page.screenshot({path:output+'/'+suffix+'-'+viewport.width+'-'+filename+'.png',fullPage:true});
          if(viewport.width===1280) writeFileSync(output+'/'+suffix+'-'+filename+'-accessibility.txt',await page.locator('main').ariaSnapshot());
        }
        assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),path+' must fit the viewport');
        const unlabeled=await page.locator('input:not([type=hidden]),select,textarea').evaluateAll(elements=>elements.filter(e=>!e.labels?.length && !e.getAttribute('aria-label') && !e.getAttribute('aria-labelledby')).map(e=>e.name||e.id));
        assert.deepEqual(unlabeled,[],path+' control labels');
        await page.keyboard.press('Tab');
        assert.ok(await page.evaluate(()=>document.activeElement.classList.contains('skip-link')),'The skip link must be the first keyboard stop');
        await Promise.all([page.waitForURL(url=>url.hash==='#main'),page.keyboard.press('Enter')]);
        assert.equal(new URL(page.url()).hash,'#main');
        await page.waitForFunction(()=>document.activeElement.id==='main');
        assert.equal(await page.evaluate(()=>document.activeElement.id),'main','Skip navigation must move keyboard focus to the content');

      }
    }
    await page.setViewportSize({width:1280,height:900});
    await page.goto(base+'/connections?client=gnome');
    await page.getByRole('button',{name:'Copy address',exact:true}).focus();
    assert.ok(await page.evaluate(()=>getComputedStyle(document.activeElement).outlineStyle!=='none'));
    await page.context().grantPermissions(['clipboard-read','clipboard-write'],{origin:new URL(base).origin});
    await page.getByRole('button',{name:'Copy address',exact:true}).click();
    assert.equal(await page.evaluate(()=>navigator.clipboard.readText()),await page.locator('#server-address').inputValue());
    await page.getByRole('button',{name:'Copy GNOME address',exact:true}).click();
    assert.equal(await page.evaluate(()=>navigator.clipboard.readText()),await page.locator('#gnome-address').inputValue());
    await page.getByRole('button',{name:'Copy username',exact:true}).click();
    assert.equal(await page.evaluate(()=>navigator.clipboard.readText()),await page.locator('#dav-username').inputValue());
    await page.evaluate(()=>navigator.clipboard.writeText(''));
    await page.evaluate(()=>document.documentElement.style.fontSize='200%');
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'Two hundred percent text resizing must reflow');
    await page.emulateMedia({colorScheme:'dark',reducedMotion:'reduce'});
    await page.goto(base+'/');
    if(output) await page.screenshot({path:output+'/'+suffix+'-dark-overview.png',fullPage:true});
    await page.emulateMedia({colorScheme:'light',reducedMotion:'reduce'});
    assert.deepEqual(unexpected,[],'Frontend assets must remain local');
  } finally {page.off('request',observe);}
  console.log('PORTAL_DESKTOP_MOBILE_KEYBOARD_LABEL_FOCUS_AND_LOCAL_ASSETS_PASSED '+suffix);
}
