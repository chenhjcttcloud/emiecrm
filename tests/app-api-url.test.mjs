import {test} from 'node:test';
import assert from 'node:assert/strict';
import {appApiUrl} from '../src/authApi.js';

test('IP子路径部署下状态、登录、上传及图片请求均保留查询并进入CRM前缀',()=>{
 for(const path of ['/api/status','/api/login','/api/logout','/api/assets/hash','/api/customers/import/parse?filename=%E5%AE%A2%E6%88%B7.csv','/api','/api?check=1']){
  assert.equal(appApiUrl(path,'/crm-audit/'),'/crm-audit'+path);
  assert.equal(appApiUrl(path,'/crm-audit'),'/crm-audit'+path);
 }
});

test('根路径和Node测试环境缺少Vite变量时保持现有API地址',()=>{
 assert.equal(appApiUrl('/api/state'),'/api/state');
 assert.equal(appApiUrl('/api/state','/'),'/api/state');
 assert.equal(appApiUrl('/api/state','///'),'/api/state');
});

test('外部URL、其他站点路径和已加前缀URL不会被错误映射',()=>{
 const objectUrl=new URL('https://example.test/api/state');
 for(const url of ['https://example.test/api/state','http://example.test/api/state','//example.test/api/state','/api-other/state','/assets/image.png','/crm-audit/api/state','api/state','data:image/png;base64,AA',objectUrl]){
  assert.equal(appApiUrl(url,'/crm-audit/'),url);
 }
});

test('静态资源CDN配置不会把API重定向到CDN地址',()=>{
 for(const base of ['https://cdn.example.test/static/','//cdn.example.test/static/','relative/',null]){
  assert.equal(appApiUrl('/api/me',base),'/api/me');
 }
});
