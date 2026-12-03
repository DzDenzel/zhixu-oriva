import importlib.util
from pathlib import Path
import tempfile,subprocess,unittest,zipfile,json,hashlib
SPEC=importlib.util.spec_from_file_location('release',Path(__file__).with_name('release.py'))
r=None
if SPEC and SPEC.loader and Path(SPEC.origin).exists():
 r=importlib.util.module_from_spec(SPEC);SPEC.loader.exec_module(r)

class ReleaseTests(unittest.TestCase):
 def setUp(self):
  self.assertIsNotNone(r,'Missing reusable release tool')
  self.tmp=tempfile.TemporaryDirectory();self.addCleanup(self.tmp.cleanup);self.root=Path(self.tmp.name).resolve()
  for args in [['init','-b','main'],['config','user.name','Release Test'],['config','user.email','release@example.invalid'],['config','core.autocrlf','false']]:self.git(*args)
  (self.root/'android/app').mkdir(parents=True)
  (self.root/'android/app/build.gradle.kts').write_text('versionCode = 2\nversionName = "2.0.0"\n',encoding='utf8')
  (self.root/'.gitignore').write_text('/work/\n/release/\n',encoding='utf8')
  (self.root/'README.md').write_bytes('中文\n'.encode('utf8'))
  self.git('add','.');self.git('commit','-m','initial')
 def git(self,*args):return subprocess.check_output(['git',*args],cwd=self.root,text=True,stderr=subprocess.DEVNULL).strip()
 def test_plan_uses_current_repository_and_never_clones(self):
  plan=r.make_plan(self.root)
  self.assertEqual(plan['root'],str(self.root.resolve()))
  self.assertEqual(plan['version'],'2.0.0')
  self.assertNotIn('clone',' '.join(str(x) for x in plan['commands']))
  self.assertIn(str(self.root/'android/.gradle-home'),[arg for command in plan['commands'] for arg in command])
 def test_second_release_reuses_same_repo_and_isolates_outputs(self):
  before=r.make_plan(self.root)
  p=self.root/'android/app/build.gradle.kts';p.write_text('versionCode = 3\nversionName = "2.0.1"\n',encoding='utf8')
  after=r.make_plan(self.root)
  self.assertEqual(before['root'],after['root']);self.assertNotEqual(before['assets'],after['assets'])
  self.assertEqual(after['tag'],'v2.0.1')
 def test_archive_is_exact_commit_and_excludes_ignored_files(self):
  (self.root/'work').mkdir();(self.root/'work/private.txt').write_text('private',encoding='utf8')
  out=self.root/'source.zip';head=self.git('rev-parse','HEAD')
  r.archive_source(self.root,head,'2.0.0',out)
  with zipfile.ZipFile(out) as z:
   self.assertEqual(z.read('zhixu-oriva-2.0.0/README.md'),'中文\n'.encode('utf8'))
   self.assertFalse(any('private' in n for n in z.namelist()))
 def test_dirty_tree_blocks_build_and_package(self):
  (self.root/'README.md').write_text('changed',encoding='utf8')
  with self.assertRaisesRegex(r.ReleaseError,'commit'):r.require_clean(self.root)
 def test_build_evidence_rejects_another_commit_or_changed_apk(self):
  apk=self.root/'sample.apk';apk.write_bytes(b'apk')
  record={'commit':'old','unsignedSHA256':r.sha256(apk)}
  with self.assertRaisesRegex(r.ReleaseError,'commit'):r.check_build_evidence(record,'new',apk)
  record['commit']='new';apk.write_bytes(b'changed')
  with self.assertRaisesRegex(r.ReleaseError,'APK'):r.check_build_evidence(record,'new',apk)
 def test_existing_asset_is_reused_only_when_digest_and_size_match(self):
  p=self.root/'a.apk';p.write_bytes(b'apk')
  calls=[]
  def upload(name,data):calls.append(name);return {'name':name,'size':len(data),'digest':'sha256:'+hashlib.sha256(data).hexdigest()}
  item=upload(p.name,p.read_bytes());calls.clear()
  r.ensure_asset(p,{p.name:item},upload);self.assertEqual(calls,[])
  r.ensure_asset(p,{},upload);self.assertEqual(calls,[p.name])
  item['digest']='sha256:'+'0'*64
  with self.assertRaisesRegex(r.ReleaseError,'digest'):r.ensure_asset(p,{p.name:item},upload)
 def test_failed_upload_is_not_silently_accepted(self):
  p=self.root/'a.apk';p.write_bytes(b'apk')
  with self.assertRaisesRegex(r.ReleaseError,'digest'):r.ensure_asset(p,{},lambda n,d:{'name':n,'size':len(d),'digest':None})
 def test_tag_is_immutable(self):
  r.check_remote_tag({'refs/tags/v2.0.0':'tag-object','refs/tags/v2.0.0^{}':'same'},'v2.0.0','same')
  with self.assertRaisesRegex(r.ReleaseError,'tag'):r.check_remote_tag({'refs/tags/v2.0.0':'other'},'v2.0.0','same')
 def test_checksums_refuse_path_traversal_and_mismatches(self):
  assets=self.root/'assets';assets.mkdir();(assets/'a.apk').write_bytes(b'apk')
  (assets/'SHA256SUMS').write_text(r.sha256(assets/'a.apk')+'  a.apk\n',encoding='utf8')
  self.assertEqual(r.verify_checksums(assets),['a.apk'])
  (assets/'SHA256SUMS').write_text('0'*64+'  ../README.md\n',encoding='utf8')
  with self.assertRaises(r.ReleaseError):r.verify_checksums(assets)
 def test_cloning_is_explicit_opt_in(self):
  args=r.parser().parse_args(['verify']);self.assertFalse(args.clone_check)


class PublishRecoveryTests(unittest.TestCase):
 setUp=ReleaseTests.setUp
 git=ReleaseTests.git
 def test_resume_after_tag_push_and_repeat_publication(self):
  from unittest.mock import patch
  from types import SimpleNamespace
  plan=r.make_plan(self.root);directory=Path(plan['assets']);directory.mkdir(parents=True)
  self.git('remote','add','origin','git@github.com:owner/repo.git')
  head=self.git('rev-parse','HEAD');name=plan['version']
  names=['zhixu-oriva-'+name+'.apk','zhixu-oriva-'+name+'-source.zip','oriva-release.cer','release-manifest.json']
  for asset in names[:3]:(directory/asset).write_bytes(asset.encode())
  r.write_json(directory/'release-manifest.json',dict(versionName=name,commit=head,certificateSHA256='A'*64))
  (directory/'SHA256SUMS').write_text(''.join(r.sha256(directory/asset)+'  '+asset+'\n' for asset in names),encoding='utf8')
  notes=self.root/'work/notes.md';notes.parent.mkdir(parents=True);notes.write_text('Release scope',encoding='utf8')
  args=SimpleNamespace(repo='owner/repo',notes=str(notes));refs={};state={'release':None,'create':0,'uploads':0,'break':True,'uploadBreak':True}
  original_git=r.git
  def fake_git(root,*items):
   if items==('remote','get-url','origin'):return 'git@github.com:owner/repo.git'
   if items==('ls-remote','origin'):return '\n'.join(value+'\t'+key for key,value in refs.items())
   return original_git(root,*items)
  def fake_execute(command,root,env,logfile=None):
   if command[:3]==['git','push','-u']:refs['refs/heads/main']=head
   elif command[:3]==['git','tag','-a']:self.git(*command[1:])
   elif command[:3]==['git','push','origin']:refs['refs/tags/'+plan['tag']]=head
   return ''
  class FakeGithub:
   def __init__(self,repo):self.base='https://api.github.com/repos/'+repo
   def call(self,url,method='GET',payload=None,missing_ok=False):
    if method=='GET':
     if '/releases/tags/' in url:return state['release'] if state['release'] and not state['release']['draft'] else None
     if '/releases?' in url:return [state['release']] if state['release'] else []
     return state['release']
    if method=='POST' and url==self.base+'/releases':
     if state['break']:state['break']=False;raise r.ReleaseError('simulated interruption after tag push')
     if state['release'] is not None:raise r.ReleaseError('Duplicate draft creation')
     state['create']+=1
     state['release']=dict(id=1,tag_name=plan['tag'],target_commitish=head,draft=True,assets=[],upload_url='https://uploads.github.com/assets{?name}',html_url='https://github.com/owner/repo/releases/tag/'+plan['tag'])
     return state['release']
    if isinstance(payload,bytes):
     if state['uploads']==2 and state['uploadBreak']:
      state['uploadBreak']=False;raise r.ReleaseError('simulated asset interruption')
     asset=r.urllib.parse.parse_qs(r.urllib.parse.urlparse(url).query)['name'][0]
     item=dict(name=asset,size=len(payload),digest='sha256:'+hashlib.sha256(payload).hexdigest());state['release']['assets'].append(item);state['uploads']+=1;return item
    if method=='PATCH':state['release'].update(payload);return state['release']
    raise AssertionError((url,method))
  with patch.object(r,'git',fake_git),patch.object(r,'execute',fake_execute),patch.object(r,'Github',FakeGithub):
   with self.assertRaisesRegex(r.ReleaseError,'simulated interruption'):r.publish(self.root,plan,args,{})
   self.assertIn('refs/tags/'+plan['tag'],refs)
   with self.assertRaisesRegex(r.ReleaseError,'asset interruption'):r.publish(self.root,plan,args,{})
   self.assertTrue(state['release']['draft']);self.assertEqual(state['uploads'],2)
   statefile=Path(plan['evidence'])/'github-release-state.json'
   # Prove saved-ID recovery, then discover the same draft when state was lost.
   self.assertEqual(r.find_release(r.Github(args.repo),plan['tag'],head,statefile)['id'],1)
   statefile.unlink()
   r.publish(self.root,plan,args,{})
   self.assertFalse(state['release']['draft']);self.assertEqual(state['create'],1);self.assertEqual(state['uploads'],5)
   statefile.unlink()
   r.publish(self.root,plan,args,{})
   self.assertEqual(state['create'],1);self.assertEqual(state['uploads'],5)

class AuditAndWindowsTests(unittest.TestCase):
 setUp=ReleaseTests.setUp
 git=ReleaseTests.git
 def test_only_approved_readme_screenshots_are_public(self):
  approved=('today-ink.png','today-atlas.png','today-phosphor.png')
  buffer=r.io.BytesIO()
  with zipfile.ZipFile(buffer,'w') as z:
   for name in approved:z.writestr('zhixu-oriva-2.1.0/docs/screenshots/'+name,b'PNG fixture')
  with zipfile.ZipFile(r.io.BytesIO(buffer.getvalue())) as z:
   self.assertEqual(r.audit_archive(z),3)
  for private in ('docs/task.md','docs/screenshots/private.png','docs/screenshots/nested/today-ink.png'):
   with self.subTest(private=private):
    buffer=r.io.BytesIO()
    with zipfile.ZipFile(buffer,'w') as z:z.writestr('zhixu-oriva-2.1.0/'+private,'private')
    with zipfile.ZipFile(r.io.BytesIO(buffer.getvalue())) as z:
     with self.assertRaises(r.ReleaseError):r.audit_archive(z)
 def test_deployment_and_workflow_sources_are_public_but_governance_is_private(self):
  buffer=r.io.BytesIO()
  with zipfile.ZipFile(buffer,'w') as z:
   z.writestr('zhixu-oriva-2.1.0/deploy/install.sh','#!/bin/sh\n')
   z.writestr('zhixu-oriva-2.1.0/.github/workflows/backend-image.yml','name: Publish backend\npassword: ${{ secrets.GITHUB_TOKEN }}\n')
  with zipfile.ZipFile(r.io.BytesIO(buffer.getvalue())) as z:
   self.assertEqual(r.audit_archive(z),2)
  for private in ('Obsidian/task.md','work/evidence.json','.secrets/password.txt','.github/private.txt'):
   with self.subTest(private=private):
    buffer=r.io.BytesIO()
    with zipfile.ZipFile(buffer,'w') as z:z.writestr('zhixu-oriva-2.1.0/'+private,'private')
    with zipfile.ZipFile(r.io.BytesIO(buffer.getvalue())) as z:
     with self.assertRaises(r.ReleaseError):r.audit_archive(z)
 def test_credentials_are_rejected(self):
  samples=[b'jarsigner -store'+b'pass example-only-password',b'https'+b'://example-user:example-password@example.invalid/path',b'password: example-only-password']
  for sample in samples:
   with self.subTest(sample=sample):
    buffer=r.io.BytesIO()
    with zipfile.ZipFile(buffer,'w') as z:z.writestr('zhixu-oriva-2.0.0/backend/application.yml',sample)
    with zipfile.ZipFile(r.io.BytesIO(buffer.getvalue())) as z:
     with self.assertRaises(r.ReleaseError):r.audit_archive(z)
 def test_required_backend_env_contract_is_preserved(self):
  buffer=r.io.BytesIO()
  with zipfile.ZipFile(buffer,'w') as z:z.writestr('zhixu-oriva-2.0.0/backend/oriva-app/src/main/resources/application.yml','password: ${ORIVA_DB_PASSWORD:example-only-password}')
  with zipfile.ZipFile(r.io.BytesIO(buffer.getvalue())) as z:
   with self.assertRaises(r.ReleaseError):r.audit_archive(z)
  valid=r.io.BytesIO()
  yml=(
   'spring:\n  datasource:\n    password: ${ORIVA_DB_PASSWORD:${PLANLOCK_DB_PASSWORD}}\n'
   '  data:\n    redis:\n      password: ${ORIVA_REDIS_PASSWORD:${PLANLOCK_REDIS_PASSWORD}}\n'
   'oriva:\n  deployment:\n    setup-token: ${ORIVA_SETUP_TOKEN:${PLANLOCK_SETUP_TOKEN:}}\n'
   '  jwt:\n    secret: ${ORIVA_JWT_SECRET:${PLANLOCK_JWT_SECRET}}\n'
   'logging:\n  level:\n    com.oriva: debug\n    com.oriva.sync.mapper: info\n'
  )
  with zipfile.ZipFile(valid,'w') as z:z.writestr('zhixu-oriva-2.6.0/backend/oriva-app/src/main/resources/application.yml',yml)
  with zipfile.ZipFile(r.io.BytesIO(valid.getvalue())) as z:
   self.assertEqual(r.audit_archive(z),1)
  invalid_effective=r.io.BytesIO()
  bad_yml=(
   '# ${ORIVA_DB_PASSWORD} ${ORIVA_REDIS_PASSWORD} ${ORIVA_JWT_SECRET}\n'
   'spring:\n  datasource:\n    password: ${ORIVA_DB_PASSWORD:${PLANLOCK_DB_PASSWORD}}\n'
   '  data:\n    redis:\n      password: ${ORIVA_REDIS_PASSWORD:${PLANLOCK_REDIS_PASSWORD}}\n'
   'oriva:\n  jwt:\n    secret: ${OTHER_SECRET}\n'
  )
  with zipfile.ZipFile(invalid_effective,'w') as z:z.writestr('zhixu-oriva-2.6.0/backend/oriva-app/src/main/resources/application.yml',bad_yml)
  with zipfile.ZipFile(r.io.BytesIO(invalid_effective.getvalue())) as z:
   with self.assertRaisesRegex(r.ReleaseError,'Required backend secret env missing: ORIVA_JWT_SECRET'):r.audit_archive(z)
  quoted_plain=r.io.BytesIO()
  quoted_yml=(
   'spring:\n  datasource:\n    "password": "hardcoded-password"\n'
   '  data:\n    redis:\n      password: ${ORIVA_REDIS_PASSWORD}\n'
   'oriva:\n  jwt:\n    secret: ${ORIVA_JWT_SECRET}\n'
  )
  with zipfile.ZipFile(quoted_plain,'w') as z:z.writestr('zhixu-oriva-2.6.0/backend/oriva-app/src/main/resources/application.yml',quoted_yml)
  with zipfile.ZipFile(r.io.BytesIO(quoted_plain.getvalue())) as z:
   with self.assertRaisesRegex(r.ReleaseError,'Plain credential/config fallback'):r.audit_archive(z)
  unicode_key=r.io.BytesIO()
  escaped_yml=(
   'spring:\n  datasource:\n    "pass\\u0077ord": "plaintext"\n'
   '  data:\n    redis:\n      password: ${ORIVA_REDIS_PASSWORD}\n'
   'oriva:\n  jwt:\n    secret: ${ORIVA_JWT_SECRET}\n'
  )
  with zipfile.ZipFile(unicode_key,'w') as z:z.writestr('zhixu-oriva-2.6.0/backend/oriva-app/src/main/resources/application.yml',escaped_yml)
  with zipfile.ZipFile(r.io.BytesIO(unicode_key.getvalue())) as z:
   with self.assertRaisesRegex(r.ReleaseError,'Plain credential/config fallback'):r.audit_archive(z)
  flat_collision=r.io.BytesIO()
  collision_yml=(
   'spring:\n  datasource:\n    password: ${ORIVA_DB_PASSWORD}\n'
   '  data:\n    redis:\n      password: ${ORIVA_REDIS_PASSWORD}\n'
   'oriva:\n  jwt:\n    secret: ${ORIVA_JWT_SECRET}\n'
   'spring.datasource.password: ${OTHER_VAR}\n'
  )
  with zipfile.ZipFile(flat_collision,'w') as z:z.writestr('zhixu-oriva-2.6.0/backend/oriva-app/src/main/resources/application.yml',collision_yml)
  with zipfile.ZipFile(r.io.BytesIO(flat_collision.getvalue())) as z:
   with self.assertRaisesRegex(r.ReleaseError,'Duplicate YAML property'):r.audit_archive(z)
  wrong_empty=r.io.BytesIO()
  wrong_empty_yml=(
   'spring:\n  datasource:\n    password: ${ORIVA_DB_PASSWORD:${PLANLOCK_DB_PASSWORD:}}\n'
   '  data:\n    redis:\n      password: ${ORIVA_REDIS_PASSWORD}\n'
   'oriva:\n  jwt:\n    secret: ${ORIVA_JWT_SECRET}\n'
  )
  with zipfile.ZipFile(wrong_empty,'w') as z:z.writestr('zhixu-oriva-2.6.0/backend/oriva-app/src/main/resources/application.yml',wrong_empty_yml)
  with zipfile.ZipFile(r.io.BytesIO(wrong_empty.getvalue())) as z:
   with self.assertRaisesRegex(r.ReleaseError,'Plain credential/config fallback'):r.audit_archive(z)
  prop_override=r.io.BytesIO()
  with zipfile.ZipFile(prop_override,'w') as z:
   z.writestr('zhixu-oriva-2.6.0/backend/oriva-app/src/main/resources/application.yml',yml)
   z.writestr('zhixu-oriva-2.6.0/backend/oriva-app/src/main/resources/application.properties','spring.datasource.password=plaintext\n')
  with zipfile.ZipFile(r.io.BytesIO(prop_override.getvalue())) as z:
   with self.assertRaisesRegex(r.ReleaseError,'Unsupported Spring config override'):r.audit_archive(z)
  for key_variant in ('import', 'additionalLocation', 'additional_location', 'IMPORT', 'im+port', 'im port', '-', '_'):
   config_import=r.io.BytesIO()
   quoted_k = f'"{key_variant}"' if any(c in key_variant for c in '+ ') else key_variant
   import_yml=yml.replace('spring:\n','spring:\n  config:\n    '+quoted_k+': optional:file:./override.properties\n',1)
   with zipfile.ZipFile(config_import,'w') as z:z.writestr('zhixu-oriva-2.6.0/backend/oriva-app/src/main/resources/application.yml',import_yml)
   with zipfile.ZipFile(r.io.BytesIO(config_import.getvalue())) as z:
    with self.assertRaisesRegex(r.ReleaseError,'Unsupported Spring config override'):r.audit_archive(z)
  sep_segment=r.io.BytesIO()
  sep_yml=yml.replace('spring:\n','spring:\n  "-":\n    config:\n      import: optional:file:./override.properties\n',1)
  with zipfile.ZipFile(sep_segment,'w') as z:z.writestr('zhixu-oriva-2.6.0/backend/oriva-app/src/main/resources/application.yml',sep_yml)
  with zipfile.ZipFile(r.io.BytesIO(sep_segment.getvalue())) as z:
   with self.assertRaisesRegex(r.ReleaseError,'Unsupported Spring config override'):r.audit_archive(z)
  for prof_yml,err_pat in [
   ('spring:\n  data-source:\n    password: ${OTHER_DB_PASSWORD}\n','Required backend secret env missing: ORIVA_DB_PASSWORD'),
   ('spring:\n  datasource:\n    pass-word: plaintext\n','Plain credential/config fallback'),
   ('spring:\n  datasource:\n    pass_word: |\n      plaintext\n','Plain credential/config fallback'),
   ('spring:\n  data:\n    re-dis:\n      pass_word: ${OTHER_REDIS}\n','Required backend secret env missing: ORIVA_REDIS_PASSWORD'),
   ('oriva:\n  deployment:\n    setup_token: ${OTHER_SETUP_TOKEN}\n','Plain credential/config fallback'),
   ('oriva:\n  jwt:\n    sec-ret: ${OTHER_JWT_SECRET}\n','Required backend secret env missing: ORIVA_JWT_SECRET'),
  ]:
   prof_override=r.io.BytesIO()
   with zipfile.ZipFile(prof_override,'w') as z:
    z.writestr('zhixu-oriva-2.6.0/backend/oriva-app/src/main/resources/application.yml',yml)
    z.writestr('zhixu-oriva-2.6.0/backend/oriva-app/src/main/resources/application-prod.yml',prof_yml)
   with zipfile.ZipFile(r.io.BytesIO(prof_override.getvalue())) as z:
    with self.assertRaisesRegex(r.ReleaseError,err_pat):r.audit_archive(z)
  for indexed_yml,err_pat in [
   (
    'spring:\n  datasource:\n    password[0]: ${ORIVA_DB_PASSWORD}\n  data:\n    redis:\n      password: ${ORIVA_REDIS_PASSWORD}\noriva:\n  jwt:\n    secret: ${ORIVA_JWT_SECRET}\n',
    'Required backend secret env missing: ORIVA_DB_PASSWORD',
   ),
   (
    'spring:\n  datasource[0]:\n    password: ${ORIVA_DB_PASSWORD}\n  data:\n    redis:\n      password: ${ORIVA_REDIS_PASSWORD}\noriva:\n  jwt:\n    secret: ${ORIVA_JWT_SECRET}\n',
    'Required backend secret env missing: ORIVA_DB_PASSWORD',
   ),
  ]:
   indexed_zip=r.io.BytesIO()
   with zipfile.ZipFile(indexed_zip,'w') as z:
    z.writestr('zhixu-oriva-2.6.0/backend/oriva-app/src/main/resources/application.yml',indexed_yml)
   with zipfile.ZipFile(r.io.BytesIO(indexed_zip.getvalue())) as z:
    with self.assertRaisesRegex(r.ReleaseError,err_pat):r.audit_archive(z)
 def test_invalid_api_endpoints_are_rejected_by_cli(self):
  script=Path(r.__file__).resolve()
  for endpoint in ['https:///api/v1/','https://example.invalid:bad/api/v1/','https://bad host/api/v1/']:
   result=subprocess.run([r.sys.executable,str(script),'plan','--root',str(self.root),'--api-base-url',endpoint],capture_output=True,text=True)
   self.assertNotEqual(result.returncode,0,endpoint)
 @unittest.skipUnless(r.os.name=='nt','Windows batch invocation')
 def test_batch_script_and_literal_arguments_with_spaces(self):
  directory=self.root/'folder with spaces';directory.mkdir();script=directory/'echo test.cmd'
  script.write_bytes(b'@echo off\r\necho [%1]\r\necho [%2]\r\n')
  output=r.execute([str(script),'argument with spaces','literal&value'],self.root,r.os.environ.copy())
  self.assertIn('["argument with spaces"]',output);self.assertIn('["literal&value"]',output)


class VersionParsingAndBridgeTests(unittest.TestCase):
 setUp=ReleaseTests.setUp
 git=ReleaseTests.git

 @staticmethod
 def _encode_uleb(value):
  out=bytearray()
  while True:
   b=value&0x7F;value>>=7
   if value:out.append(b|0x80)
   else:out.append(b);break
  return bytes(out)

 @classmethod
 def _build_synthetic_dex(cls,classes):
  import struct
  strings=[];types=[];fields=[];class_defs=[]
  def intern_str(s):
   if s not in strings:strings.append(s)
   return strings.index(s)
  def intern_type(t):
   si=intern_str(t)
   if si not in types:types.append(si)
   return types.index(si)
  for desc,entries in classes:
   ct=intern_type(desc)
   for fname,ftype,_ in entries:
    fields.append((ct,intern_type(ftype),intern_str(fname)))
  for _,entries in classes:
   for _,_,val in entries:
    if isinstance(val,str):intern_str(val)
  header=bytearray(0x70)
  body=bytearray()
  def align4():
   while (len(header)+len(body))%4:body.append(0)
  str_offs=[]
  for s in strings:
   str_offs.append(len(header)+len(body))
   raw=s.encode('utf8');body.extend(cls._encode_uleb(len(raw))+raw+b'\x00')
  align4();so=len(header)+len(body)
  for off in str_offs:body.extend(struct.pack('<I',off))
  to=len(header)+len(body)
  for si in types:body.extend(struct.pack('<I',si))
  fo=len(header)+len(body)
  for ct,ft,fn in fields:body.extend(struct.pack('<HHI',ct,ft,fn))
  field_cursor=0
  for desc,entries in classes:
   ct=types.index(strings.index(desc))
   cd_off=len(header)+len(body)
   body.extend(cls._encode_uleb(len(entries))+b'\x00\x00\x00')
   for i in range(len(entries)):
    diff=field_cursor if i==0 else 1
    body.extend(cls._encode_uleb(diff)+cls._encode_uleb(0x8))
    field_cursor+=1
   sv_off=len(header)+len(body)
   body.extend(cls._encode_uleb(len(entries)))
   for _,_,val in entries:
    if isinstance(val,bool):body.append(31|((1 if val else 0)<<5))
    elif val is None:body.append(30)
    elif isinstance(val,int):
     raw=val.to_bytes(max(1,(val.bit_length()+7)//8),'little')
     body.append(4|((len(raw)-1)<<5));body.extend(raw)
    elif isinstance(val,str):
     si=strings.index(val);raw=si.to_bytes(max(1,(si.bit_length()+7)//8),'little')
     body.append(23|((len(raw)-1)<<5));body.extend(raw)
   class_defs.append((ct,cd_off,sv_off))
  align4();co=len(header)+len(body)
  for ct,cd_off,sv_off in class_defs:
   body.extend(struct.pack('<8I',ct,0,0,0,0,0,cd_off,sv_off))
  struct.pack_into('<II',header,0x38,len(strings),so)
  struct.pack_into('<II',header,0x40,len(types),to)
  struct.pack_into('<II',header,0x50,len(fields),fo)
  struct.pack_into('<II',header,0x60,len(class_defs),co)
  return bytes(header+body)

 def test_version_parses_conditional_bridge_expression_and_classic_literals(self):
  gradle=self.root/'android/app/build.gradle.kts'
  cases=[
   (
    'android {\n    defaultConfig {\n        versionCode = 9\n'
    '        versionName = if (legacyBridge) "2.6.0-bridge" else "2.6.0"\n    }\n}\n',
    ('2.6.0',9),
   ),
   (
    '// versionCode = 1\n// versionName = "1.0.0"\n'
    '/* /* nested */ versionCode = 2\n   versionName = "2.0.0-bridge" */\n'
    'val note = "versionName = \\"9.9.9\\""\n'
    'versionCode = 9\n'
    'versionName = if (legacyBridge || resolvedAppId == "com.planlock.app") {\n'
    '    "2.6.0-rc1-bridge"\n} else {\n    "2.6.0-rc1"\n}\n'
    'buildConfigField("boolean", "IS_LEGACY_BRIDGE", "false")\n',
    ('2.6.0-rc1',9),
   ),
   ('versionCode = 8\nversionName = "2.5.0"\n',('2.5.0',8)),
   ('versionCode = 2\nversionName = "2.0.0"\n',('2.0.0',2)),
   (
    'val sample = """\nversionCode = 1\nversionName = "9.9.9"\n"""\n'
    'android {\n    defaultConfig {\n        val brace = \'}\'\n        versionCode = 9\n'
    '        versionName = if (legacyBridge) "2.6.0-bridge" else "2.6.0"\n    }\n}\n',
    ('2.6.0',9),
   ),
  ]
  for content,expected in cases:
   with self.subTest(expected=expected):
    gradle.write_text(content,encoding='utf8')
    self.assertEqual(r.version(self.root),expected)

 def test_version_rejects_missing_commented_bridge_and_invalid_values(self):
  gradle=self.root/'android/app/build.gradle.kts'
  missing_cases=[
   'versionCode = 9\n',
   'versionName = "2.6.0"\n',
   '// versionCode = 9\n// versionName = "2.6.0"\n',
   'versionCode = 9\nversionName = if (legacyBridge) "2.6.0-bridge"\n',
   'versionCode = 9\nversionName = resolvedVersion()\n',
  ]
  for content in missing_cases:
   with self.subTest(missing=content):
    gradle.write_text(content,encoding='utf8')
    with self.assertRaisesRegex(r.ReleaseError,'missing'):r.version(self.root)
  unsafe_cases=[
   'versionCode = 9\nversionName = "2.6.0-bridge"\n',
   'versionCode = 9\nversionName = if (legacyBridge) "2.6.0" else "2.6.0-bridge"\n',
   'versionCode = 9\nversionName = if (legacyBridge) "2.6.0-bridge" else "2.6.0/evil"\n',
   'versionCode = 9\nversionName = ""\n',
   'versionCode = 9\nversionName = "v2.6.0"\n',
  ]
  for content in unsafe_cases:
   with self.subTest(unsafe=content):
    gradle.write_text(content,encoding='utf8')
    with self.assertRaisesRegex(r.ReleaseError,'Unsafe version name'):r.version(self.root)

 def test_make_plan_uses_prefer_offline_npm_ci_for_sdk_and_web(self):
  plan=r.make_plan(self.root)
  self.assertEqual(plan['commands'][3],['npm','ci','--prefer-offline','--no-audit','--no-fund'])
  self.assertEqual(plan['commands'][5],['npm','ci','--prefer-offline','--no-audit','--no-fund'])
  self.assertNotIn('--offline',[arg for cmd in plan['commands'] for arg in cmd])

 def test_verify_legacy_bridge_apk_validates_dual_buildconfig(self):
  dex=self._build_synthetic_dex([
   ('Lcom/oriva/core/api/BuildConfig;',[('BUILD_TYPE','Ljava/lang/String;','release'),('USE_MOCK','Z',False)]),
   ('Lcom/oriva/app/BuildConfig;',[('APPLICATION_ID','Ljava/lang/String;','com.planlock.app'),('IS_LEGACY_BRIDGE','Z',True),('VERSION_CODE','I',9),('VERSION_NAME','Ljava/lang/String;','2.6.0-bridge')]),
  ])
  apk=self.root/'bridge.apk'
  with zipfile.ZipFile(apk,'w') as z:z.writestr('classes.dex',dex)
  badging="package: name='com.planlock.app' versionCode='9' versionName='2.6.0-bridge'"
  info=r.verify_legacy_bridge_apk(apk,'2.6.0',9,badging=badging)
  self.assertTrue(info['app']['IS_LEGACY_BRIDGE'])
  self.assertEqual(info['app']['APPLICATION_ID'],'com.planlock.app')
  with self.assertRaisesRegex(r.ReleaseError,'badging'):
   r.verify_legacy_bridge_apk(apk,'2.6.0',9,badging="package: name='com.oriva.app' versionCode='9' versionName='2.6.0'")
  wrong_dex=self._build_synthetic_dex([
   ('Lcom/oriva/core/api/BuildConfig;',[('BUILD_TYPE','Ljava/lang/String;','release'),('USE_MOCK','Z',False)]),
   ('Lcom/oriva/app/BuildConfig;',[('APPLICATION_ID','Ljava/lang/String;','com.oriva.app'),('IS_LEGACY_BRIDGE','Z',False),('VERSION_CODE','I',9),('VERSION_NAME','Ljava/lang/String;','2.6.0')]),
  ])
  wrong_apk=self.root/'official.apk'
  with zipfile.ZipFile(wrong_apk,'w') as z:z.writestr('classes.dex',wrong_dex)
  with self.assertRaisesRegex(r.ReleaseError,'Legacy bridge'):
   r.verify_legacy_bridge_apk(wrong_apk,'2.6.0',9)

if __name__=='__main__':unittest.main()
