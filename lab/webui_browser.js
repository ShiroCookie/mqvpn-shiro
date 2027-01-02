// Bedient die WebUI im echten Browser; von webui_test.sh aufgerufen.
const { chromium } = require('playwright');
const fs = require('fs');
const [password, dir] = process.argv.slice(2);
const U = 'https://127.0.0.1:8444/';
let fail = false;
const ok = (c, t) => { console.log((c ? 'ok   ' : 'FAIL ') + t); if (!c) fail = true; };

(async () => {
  const b = await chromium.launch({ args: ['--no-proxy-server'] });
  const errors = [];
  for (const [name, o] of Object.entries({
    desktop: { viewport: { width: 1280, height: 860 }, colorScheme: 'light' },
    handy: { viewport: { width: 390, height: 844 }, colorScheme: 'dark', hasTouch: true, isMobile: true },
    schmal: { viewport: { width: 320, height: 640 }, colorScheme: 'light', isMobile: true },
  })) {
    const c = await b.newContext({ ignoreHTTPSErrors: true, deviceScaleFactor: 2, ...o });
    const p = await c.newPage();
    p.setDefaultTimeout(8000);
    p.on('pageerror', e => errors.push(String(e)));
    p.on('console', m => { if (/Content.Security|Refused to/.test(m.text())) errors.push(m.text()); });
    p.on('request', r => { if (!r.url().startsWith(U)) errors.push('fremd: ' + r.url()); });
    const shot = n => p.screenshot({ path: `${dir}/${name}-${n}.png`, fullPage: true });
    const fits = async n => ok(await p.evaluate(() => document.documentElement.scrollWidth <= innerWidth), `${name}: ${n} passt in die Breite`);
    await p.goto(U);
    await p.fill('#login [name=password]', 'falsch, aber lang');
    await p.click('#login button');
    await p.getByText('falsches Passwort').waitFor();
    await shot('login');
    await p.fill('#login [name=password]', password);
    await p.click('#login button');
    await p.locator('.row').first().waitFor();
    await p.locator('.row').first().click();
    await p.waitForTimeout(4500);
    ok(/bit\/s/.test(await p.textContent('#t-down')), `${name}: Tempo wird angezeigt`);
    ok(await p.locator('.more .path').count() >= 1, `${name}: Leitungen bleiben offen`);
    await fits('Übersicht'); await shot('uebersicht');

    await p.click('nav a[href="#clients"]');
    await p.click('#add');
    const n = 'Gerät ' + name;
    await p.fill('#dlg-add [name=name]', 'a:b');
    await p.click('#dlg-add .main');
    await p.getByText('Name: nur Buchstaben').waitFor();
    await p.fill('#dlg-add [name=name]', n);
    await p.click('#dlg-add .main');
    await p.locator('#dlg-link svg').waitFor();
    if (name === 'desktop') {
      await p.locator('#qr').screenshot({ path: dir + '/qr.png' });
      fs.writeFileSync(dir + '/qr.txt', await p.inputValue('#link'));
    }
    await p.screenshot({ path: `${dir}/${name}-qr.png` });
    await p.click('#dlg-link .close');
    await p.waitForFunction(() => !document.querySelector('#link').value && !document.querySelector('#qr svg'));
    ok(true, `${name}: Schlüssel nach dem Schließen weg`);
    const row = p.locator('.user', { hasText: n });
    await row.waitFor();
    await fits('Clients'); await shot('clients');
    // die Antwort eines Servers, der die Änderung noch nicht kennt
    if (name === 'handy') await p.route('**/api/clients/remove', async r => r.fulfill({ response: await r.fetch(), json: { live: false } }));
    await row.getByRole('button', { name: /^Löschen/ }).click();
    await p.locator('#dlg-ask').waitFor();
    await p.screenshot({ path: `${dir}/${name}-frage.png` });
    await p.click('#ask-yes');
    await row.waitFor({ state: 'detached' });
    ok(await p.locator('#note').isVisible() === (name === 'handy'), `${name}: Hinweis nur, wenn der Server es noch nicht weiß`);
    ok(true, `${name}: anlegen und löschen`);

    // eine gescheiterte Abfrage: das Formular bleibt zu, bis die Werte da sind
    let broken = name === 'desktop';
    await p.route('**/api/server', r => broken ? r.fulfill({ status: 400, json: { error: 'kaputt' } }) : r.continue());
    await p.click('nav a[href="#server"]');
    if (broken) {
      await p.getByText('kaputt').waitFor();
      ok(await p.isDisabled('[name=link_host]') && await p.isDisabled('#settings-form .main'), `${name}: Formular gesperrt ohne Werte`);
      broken = false;
      await p.waitForFunction(() => !document.querySelector('[name=link_host]').disabled);
      ok(await p.isChecked('[name=allow_tunnel]'), `${name}: danach mit den echten Werten`);
      // ein fertiges Update lässt Getipptes stehen
      await p.fill('[name=link_host]', 'getippt.example');
      const state = phase => r => r.fulfill({ json: { update: { phase, available: null, note: 'fertig', failed: false } } });
      await p.route('**/api/update/check', r => r.fulfill({ json: {} }));
      await p.route('**/api/update', state('checking'));
      await p.evaluate(() => document.querySelector('#update-check').click());
      await p.getByText('Suche nach Updates').waitFor();
      await p.unroute('**/api/update');
      await p.route('**/api/update', state(''));
      await p.getByText('fertig').waitFor();
      await p.waitForTimeout(500);
      ok(await p.inputValue('[name=link_host]') === 'getippt.example', `${name}: Getipptes bleibt nach der Update-Suche`);
    }
    await p.waitForFunction(() => /\d/.test(document.querySelector('#version').textContent));
    await p.fill('[name=link_host]', '10.9.9.9:4433');
    await p.click('#settings-form .main');
    await p.getByText('Gespeichert.').waitFor();
    await fits('Server'); await shot('server');
    await p.reload();
    await p.locator('#server').waitFor();
    ok(true, `${name}: bleibt nach dem Neuladen angemeldet`);
    await p.click('#logout');
    await p.locator('#login-form').waitFor();
    await c.close();
  }
  ok(!errors.length, 'keine Fehler, nichts von fremden Servern ' + errors.join(' | '));
  await b.close();
  process.exit(fail ? 1 : 0);
})().catch(e => { console.log('FAIL ' + e.message.split('\n').slice(0, 6).join(' ')); process.exit(1); });
