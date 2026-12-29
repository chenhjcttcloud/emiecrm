import {test} from 'node:test';
import assert from 'node:assert/strict';
import {randomUUID, scryptSync} from 'node:crypto';
import mysql from 'mysql2/promise';

test('业务人员可读取启用签单人姓名，系统用户资料仍需管理权限', async () => {
  const base = process.env.CRM_TEST_BASE_URL;
  const database = process.env.CRM_DB_NAME;
  assert.ok(base && database?.endsWith('_test'), '只允许隔离测试环境');
  assert.equal((await (await fetch(base + '/api/status')).json()).testMode, true);
  const db = await mysql.createConnection({host: process.env.CRM_DB_HOST, port: Number(process.env.CRM_DB_PORT || 3306),
    user: process.env.CRM_DB_USER, password: process.env.CRM_DB_PASSWORD || process.env.MYSQL_PASSWORD, database});
  const prefix = 'member-' + randomUUID();
  const sales = prefix + '-sales', colleague = prefix + '-peer', disabled = prefix + '-off', finance = prefix + '-fin';
  const names = [sales, colleague, disabled, finance];
  const password = randomUUID();
  const request = async (path, token, expected = 200, body) => {
    const response = await fetch(base + '/api/' + path, {
      method: body ? 'POST' : 'GET',
      headers: {'Content-Type': 'application/json', ...(token ? {Authorization: 'Bearer ' + token} : {})},
      body: body ? JSON.stringify(body) : undefined,
    });
    const data = await response.json();
    assert.equal(response.status, expected, JSON.stringify(data));
    return data;
  };
  const login = async name => (await request('login', null, 200, {name, password})).token;
  try {
    assert.equal((await db.query('SELECT DATABASE() AS name'))[0][0].name, database);
    for (const name of names) {
      const salt = randomUUID();
      await db.query('INSERT INTO users(name,salt,password,role) VALUES(?,?,?,?)',
        [name, salt, scryptSync(password, salt, 64).toString('hex'), name === finance ? '财务' : '销售']);
      await db.query('INSERT INTO user_profiles(name,display_name,status) VALUES(?,?,?)',
        [name, name, name === disabled ? '停用' : '启用']);
    }
    const token = await login(sales);
    await request('system/member-names', null, 401);
    await request('system/users', token, 403);
    const members = await request('system/member-names', token);
    assert.ok(members.every(name => typeof name === 'string'));
    assert.ok(members.includes(sales) && members.includes(colleague));
    assert.ok(!members.includes(disabled));
    await request('system/member-names', await login(finance), 403);
  } finally {
    await db.query('DELETE FROM auth_sessions WHERE user_name IN (?)', [names]);
    await db.query('DELETE FROM user_profiles WHERE name IN (?)', [names]);
    await db.query('DELETE FROM users WHERE name IN (?)', [names]);
    await db.end();
  }
});
