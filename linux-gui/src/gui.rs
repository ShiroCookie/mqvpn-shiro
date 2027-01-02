//! The window: three tabs (Übersicht, Statistik, Einstellungen).
//! It mirrors [AppState] (which outlives it) and sends changes back to it.

use crate::config::Settings;
use crate::history::{self, SessionRec};
use crate::ifaces::Iface;
use crate::state::{apply_text, rate_text, state_title, AppState, Line, Rate, UpdateState};
use crate::supervisor::State;
use gpui_kit::component::button::*;
use gpui_kit::component::input::{Input, InputState};
use gpui_kit::component::scroll::ScrollableElement;
use gpui_kit::component::switch::Switch;
use gpui_kit::component::*;
use gpui_kit::prelude::FluentBuilder as _;
use gpui_kit::*;
use std::collections::{HashMap, VecDeque};

/// "system" follows the desktop (xdg-desktop-portal color-scheme), else fixed.
pub fn apply_theme(mode: &str, window: Option<&mut Window>, cx: &mut App) {
    match mode {
        "dark" => Theme::change(ThemeMode::Dark, window, cx),
        "light" => Theme::change(ThemeMode::Light, window, cx),
        _ => Theme::sync_system_appearance(window, cx),
    }
    brand(cx);
}

/// Indigo instead of the default black/white for buttons, switches and focus.
fn brand(cx: &mut App) {
    let t = Theme::global_mut(cx);
    let dark = t.is_dark();
    let base: Hsla = rgb(if dark { 0x818cf8 } else { 0x6366f1 }).into();
    let hover: Hsla = rgb(if dark { 0x6366f1 } else { 0x4f46e5 }).into();
    let fg: Hsla = rgb(0xffffff).into();
    let switch_off = t.muted_foreground.opacity(0.35);
    macro_rules! set {
        ($($f:ident = $v:expr),+ $(,)?) => {
            $( t.colors.$f = $v; t.tokens.$f = $v.into(); )+
        };
    }
    set!(
        primary = base,
        primary_hover = hover,
        primary_active = hover,
        primary_foreground = fg,
        button_primary = base,
        button_primary_hover = hover,
        button_primary_active = hover,
        button_primary_foreground = fg,
        ring = base,
        switch = switch_off,
    );
}

pub struct MainView {
    app: Entity<AppState>,
    server: Entity<InputState>,
    key: Entity<InputState>,
    server_name: Entity<InputState>,
    pin: Entity<InputState>,
    dns: Entity<InputState>,
    mqvpn_path: Entity<InputState>,
    split_routes: Entity<InputState>,
    home_nets: Entity<InputState>,
    web_ui: Entity<InputState>,
    bypass: Entity<InputState>,
    link: Entity<InputState>,
    /// Result of the last link import (text, ok).
    link_msg: Option<(String, bool)>,
    /// What the last click on "Übernehmen" did (text, ok).
    apply_msg: Option<(String, bool)>,
    show_log: bool,
    tab: Tab,

    // mirror of AppState, refreshed whenever it changes
    settings: Settings,
    ifaces: Vec<Iface>,
    rates: HashMap<String, Rate>,
    state: State,
    status_msg: String,
    active_paths: Vec<String>,
    lines: HashMap<String, Line>,
    log: VecDeque<String>,
    note: Option<String>,
    session: Option<SessionRec>,
    history: Vec<SessionRec>,
    rate_hist: Vec<(u64, u64)>,
    update: Option<crate::update::Available>,
    update_state: UpdateState,
    _subs: Vec<Subscription>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Tab {
    Overview,
    Stats,
    Settings,
}

/// Fixed colour per kind of line, so a line keeps its colour in every row;
/// a second line of the same kind gets the lighter shade.
fn line_color(lines: &[history::LineStats], i: usize) -> Hsla {
    let kind = lines[i].kind.as_str();
    let nth = lines[..i].iter().filter(|l| l.kind == kind).count();
    kind_color(kind, nth)
}

fn kind_color(kind: &str, nth: usize) -> Hsla {
    let (base, light) = match kind {
        "WLAN" => (0x22c55e, 0x86efac),
        "USB-Tethering" => (0x3b82f6, 0x93c5fd),
        "Mobilfunk" => (0xa855f7, 0xd8b4fe),
        "LAN" => (0xf59e0b, 0xfcd34d),
        _ => (0x14b8a6, 0x5eead4),
    };
    rgb(if nth == 0 { base } else { light }).into()
}

impl MainView {
    pub fn new(app: Entity<AppState>, window: &mut Window, cx: &mut Context<Self>) -> Self {
        let s = app.read(cx).settings.clone();
        let input = |v: &str, ph: &str, masked: bool, window: &mut Window, cx: &mut Context<Self>| {
            let (v, ph) = (v.to_string(), ph.to_string());
            cx.new(|cx| InputState::new(window, cx).placeholder(ph).default_value(v).masked(masked))
        };
        let server = input(&s.server, "vpn.example.de:8443", false, window, cx);
        let key = input(&s.key, "Schlüssel vom Server", true, window, cx);
        let server_name = input(&s.server_name, "nur nötig bei IP-Adresse oben", false, window, cx);
        let pin = input(&s.pin, "optional, aus mqvpn --show-link", false, window, cx);
        let dns = input(&s.dns, "1.1.1.1, 8.8.8.8", false, window, cx);
        let mqvpn_path = input(&s.mqvpn_path, &crate::embedded::empty_path_hint(), false, window, cx);
        let bypass = input(&s.bypass, "z. B. WireGuard-Endpoint: wg.example.de, 203.0.113.50", false, window, cx);
        let link = input("", "mqvpn://… vom Server (sudo mqvpn-server-info) – leer = aus der Zwischenablage", false, window, cx);
        let split_routes = input(&s.split_routes, "leer = gesamter Verkehr · z. B. 192.168.178.0/24, 10.20.0.0/16", false, window, cx);
        let home_nets = input(&s.home_nets, "z. B. 192.168.178.0/24", false, window, cx);
        let web_ui = input(&s.web_ui, "z. B. 192.168.178.5:8444", false, window, cx);

        let mut subs = vec![
            cx.observe(&app, |v, _, cx| {
                v.sync(cx);
                cx.notify();
            }),
            // desktop switched light/dark
            cx.observe_window_appearance(window, |v, window, cx| {
                if v.settings.theme == "system" {
                    apply_theme("system", Some(window), cx);
                }
            }),
        ];
        // typing shows or hides the bar with "Übernehmen" at once
        for e in [&server, &key, &server_name, &pin, &dns, &mqvpn_path, &split_routes, &home_nets, &bypass, &web_ui] {
            subs.push(cx.observe(e, |_, _, cx| cx.notify()));
        }
        apply_theme(&s.theme, Some(window), cx);

        let mut v = Self {
            app,
            server,
            key,
            server_name,
            pin,
            dns,
            mqvpn_path,
            split_routes,
            home_nets,
            web_ui,
            bypass,
            link,
            link_msg: None,
            apply_msg: None,
            show_log: false,
            tab: Tab::Overview,
            settings: s,
            ifaces: Vec::new(),
            rates: HashMap::new(),
            state: State::Stopped,
            status_msg: String::new(),
            active_paths: Vec::new(),
            lines: HashMap::new(),
            log: VecDeque::new(),
            note: None,
            session: None,
            history: Vec::new(),
            rate_hist: Vec::new(),
            update: None,
            update_state: UpdateState::Idle,
            _subs: subs,
        };
        v.sync(cx);
        v
    }

    fn sync(&mut self, cx: &App) {
        let a = self.app.read(cx);
        self.settings = a.settings.clone();
        self.ifaces = a.ifaces.clone();
        self.rates = a.rates.clone();
        self.state = a.state;
        self.status_msg = a.status_msg.clone();
        self.active_paths = a.active_paths.clone();
        self.lines = a.lines.clone();
        self.log = a.log.clone();
        self.note = a.note.clone();
        self.session = a.recorder.current().cloned();
        self.history = a.history.iter().take(7).cloned().collect();
        self.rate_hist = a.rate_hist.iter().copied().collect();
        self.update = a.update.clone();
        self.update_state = a.update_state.clone();
    }

    /// The settings with what the text fields say now.
    fn typed(&self, cx: &App) -> Settings {
        let v = |e: &Entity<InputState>| e.read(cx).value().trim().to_string();
        let mut s = self.settings.clone();
        s.server = v(&self.server);
        s.key = v(&self.key);
        s.server_name = v(&self.server_name);
        s.pin = v(&self.pin);
        s.dns = v(&self.dns);
        s.mqvpn_path = v(&self.mqvpn_path);
        s.split_routes = v(&self.split_routes);
        s.home_nets = v(&self.home_nets);
        s.web_ui = v(&self.web_ui);
        s.bypass = v(&self.bypass);
        s
    }

    /// Text fields + toggles → AppState (saved).
    fn collect(&mut self, cx: &mut Context<Self>) {
        let s = self.typed(cx);
        self.settings = s.clone();
        self.app.update(cx, |a, cx| a.set_settings(s, false, cx));
    }

    fn connect(&mut self, cx: &mut Context<Self>) {
        self.collect(cx);
        self.app.update(cx, |a, cx| a.connect(cx));
    }

    /// "Übernehmen": saves the text fields; a running tunnel restarts with them.
    fn apply(&mut self, cx: &mut Context<Self>) {
        let running = self.app.read(cx).running();
        let s = self.typed(cx);
        self.apply_msg = Some(apply_text(s != self.settings, running, &s.problems()));
        if running {
            self.connect(cx);
        } else {
            self.collect(cx);
        }
        cx.notify();
    }

    fn disconnect(&mut self, cx: &mut Context<Self>) {
        self.app.update(cx, |a, cx| a.disconnect(cx));
    }

    /// Interface/option toggles take effect right away while running.
    fn settings_changed(&mut self, cx: &mut Context<Self>) {
        let s = self.settings.clone();
        self.app.update(cx, |a, cx| a.set_settings(s, true, cx));
    }

    /// `mqvpn://` link from the field (or the clipboard when it is empty) → server, key, pin.
    fn import_link(&mut self, window: &mut Window, cx: &mut Context<Self>) {
        self.collect(cx);
        let mut text = self.link.read(cx).value().trim().to_string();
        if text.is_empty() {
            text = cx.read_from_clipboard().and_then(|c| c.text()).unwrap_or_default().trim().to_string();
        }
        let mut s = self.settings.clone();
        match s.apply_link(&text) {
            Ok(server) => {
                for (e, v) in [(&self.server, &s.server), (&self.key, &s.key), (&self.pin, &s.pin), (&self.server_name, &s.server_name)] {
                    let v = v.clone();
                    e.update(cx, |i, cx| i.set_value(v, window, cx));
                }
                self.link.update(cx, |i, cx| i.set_value(String::new(), window, cx));
                self.settings = s.clone();
                self.app.update(cx, |a, cx| a.set_settings(s, true, cx));
                self.link_msg = Some((format!("Übernommen: {server} (Schlüssel und Pin aus dem Link)"), true));
            }
            Err(e) if text.is_empty() => self.link_msg = Some((format!("{e} – Link ins Feld einfügen oder kopieren"), false)),
            Err(e) => self.link_msg = Some((e, false)),
        }
        cx.notify();
    }

    /// After an update: stop cleanly and start the new version (reconnects if it was connected).
    fn restart(&mut self, cx: &mut Context<Self>) {
        let was_running = self.app.read(cx).running();
        self.app.update(cx, |a, _| a.shutdown());
        let mut c = std::process::Command::new("/usr/local/bin/mqvpn-gui");
        c.arg("--replace"); // wait until this one is gone (see single.rs)
        if was_running {
            c.arg("--connect");
        }
        if let Err(e) = c.spawn() {
            eprintln!("mqvpn-gui: Neustart: {e}");
        }
        cx.quit();
    }

    fn render_update(&self, cx: &mut Context<Self>) -> Option<Div> {
        let t = cx.theme();
        let (text, button): (String, Option<Button>) = match (&self.update_state, &self.update) {
            (UpdateState::Installing(None), _) => ("Update wird vorbereitet …".into(), None),
            (UpdateState::Installing(Some(p)), _) if p.fraction() == Some(1.0) => {
                ("Update geladen, wird geprüft und installiert …".into(), None)
            }
            (UpdateState::Installing(Some(p)), _) => (format!("Update wird geladen: {}", p.text()), None),
            (UpdateState::Installed(tag), _) => (
                format!("Update auf {tag} installiert – neu starten, um es zu nutzen."),
                Some(Button::new("upd-restart").primary().label("Neu starten").on_click(cx.listener(|v, _, _, cx| v.restart(cx)))),
            ),
            (UpdateState::Failed(e), Some(_)) => (
                format!("Update fehlgeschlagen: {e}"),
                Some(Button::new("upd-retry").outline().label("Nochmal").on_click(cx.listener(|v, _, _, cx| {
                    v.app.update(cx, |a, cx| a.install_update(cx));
                }))),
            ),
            (UpdateState::Failed(e), None) => (format!("Update fehlgeschlagen: {e}"), None),
            (UpdateState::Idle, Some(a)) => (
                format!("Update verfügbar: {} (installiert: {})", a.tag, crate::update::RELEASE),
                Some(Button::new("upd-install").primary().label("Jetzt aktualisieren").on_click(cx.listener(|v, _, _, cx| {
                    v.app.update(cx, |a, cx| a.install_update(cx));
                }))),
            ),
            (UpdateState::Idle, None) => return None,
        };
        let failed = matches!(self.update_state, UpdateState::Failed(_));
        let accent: Hsla = rgb(0x6366f1).into();
        let bar = match &self.update_state {
            UpdateState::Installing(Some(p)) => p.fraction(),
            _ => None,
        };
        Some(
            h_flex()
                .gap_3()
                .items_center()
                .px_4()
                .py_3()
                .rounded_xl()
                .bg(if failed { t.warning.opacity(0.12) } else { Hsla::from(rgb(0x6366f1)).opacity(0.1) })
                .child(Self::icon("icons/download.svg", 16., if failed { t.warning } else { rgb(0x6366f1).into() }))
                .child(
                    v_flex()
                        .flex_1()
                        .min_w_0()
                        .gap_1p5()
                        .child(div().text_sm().whitespace_normal().child(text))
                        .when_some(bar, |d, f| {
                            d.child(
                                div()
                                    .w_full()
                                    .h(px(6.))
                                    .rounded_sm()
                                    .overflow_hidden()
                                    .bg(accent.opacity(0.2))
                                    .child(div().h_full().w(relative(f)).bg(accent)),
                            )
                        }),
                )
                .when_some(button, |d, b| d.child(div().flex_none().child(b))),
        )
    }

    /// Opens the server's web UI in the browser and remembers its address.
    fn open_web_ui(&mut self, cx: &mut Context<Self>) {
        let typed = self.web_ui.read(cx).value().trim().to_string();
        let Some(url) = crate::config::web_ui_url(&typed) else { return };
        self.settings.web_ui = typed;
        let s = self.settings.clone();
        self.app.update(cx, |a, cx| a.set_settings(s, false, cx));
        cx.open_url(&url);
    }

    fn export(&mut self, cx: &mut Context<Self>) {
        self.collect(cx);
        self.app.update(cx, |a, cx| a.export(cx));
    }

    // ---------- small building blocks ----------

    fn status_color(&self, cx: &App) -> Hsla {
        let t = cx.theme();
        match self.state {
            State::Connected => t.success,
            State::Connecting | State::Reconnecting | State::Waiting => t.warning,
            State::Error => t.danger,
            State::Stopped => t.muted_foreground,
        }
    }

    fn status_icon(&self) -> &'static str {
        match self.state {
            State::Connected => "icons/shield-check.svg",
            State::Connecting | State::Reconnecting | State::Waiting => "icons/shield-ellipsis.svg",
            State::Error => "icons/shield-alert.svg",
            State::Stopped => "icons/shield.svg",
        }
    }

    fn kind_icon(kind: &str) -> &'static str {
        match kind {
            "WLAN" => "icons/wifi.svg",
            "LAN" => "icons/cable.svg",
            "USB-Tethering" => "icons/usb.svg",
            "Mobilfunk" => "icons/smartphone.svg",
            _ => "icons/network.svg",
        }
    }

    fn icon(path: &'static str, size: f32, color: Hsla) -> Svg {
        svg().path(path).flex_none().size(px(size)).text_color(color)
    }

    /// Card background: a soft tint over the window background.
    fn card(cx: &App) -> Div {
        let t = cx.theme();
        v_flex()
            .gap_4()
            .p_5()
            .rounded_xl()
            .border_1()
            .border_color(t.border.opacity(0.7))
            .bg(if t.is_dark() { t.muted.opacity(0.35) } else { t.background })
            .shadow_sm()
    }

    fn card_title(icon: &'static str, title: &str, sub: &str, cx: &App) -> Div {
        let t = cx.theme();
        h_flex()
            .gap_3()
            .items_center()
            .child(
                div()
                    .size(px(34.))
                    .flex_none()
                    .rounded_lg()
                    .bg(t.primary.opacity(0.08))
                    .flex()
                    .items_center()
                    .justify_center()
                    .child(Self::icon(icon, 18., t.foreground.opacity(0.8))),
            )
            .child(
                v_flex()
                    .child(div().font_weight(FontWeight::SEMIBOLD).child(title.to_string()))
                    .when(!sub.is_empty(), |d| d.child(div().text_xs().text_color(t.muted_foreground).child(sub.to_string()))),
            )
    }

    fn pill(text: &str, color: Hsla) -> Div {
        div()
            .flex_none()
            .px_2()
            .py_0p5()
            .rounded_full()
            .bg(color.opacity(0.14))
            .text_color(color)
            .text_xs()
            .font_weight(FontWeight::MEDIUM)
            .child(text.to_string())
    }

    fn field(label: &str, input: &Entity<InputState>, cx: &App) -> Div {
        v_flex()
            .gap_1p5()
            .flex_1()
            .child(div().text_sm().font_weight(FontWeight::MEDIUM).text_color(cx.theme().foreground.opacity(0.85)).child(label.to_string()))
            .child(Input::new(input))
    }

    /// A row with a switch on the right and a short explanation under the title.
    fn toggle_row(title: &str, desc: &str, switch: Switch, cx: &App) -> Div {
        h_flex()
            .gap_4()
            .items_center()
            .child(
                v_flex()
                    .flex_1()
                    .min_w_0()
                    .child(div().text_sm().font_weight(FontWeight::MEDIUM).child(title.to_string()))
                    .child(div().text_xs().text_color(cx.theme().muted_foreground).whitespace_normal().child(desc.to_string())),
            )
            .child(div().flex_none().child(switch))
    }

    /// One option of a segmented control (tabs, scheduler, theme).
    fn seg(id: &'static str, icon: Option<&'static str>, label: &str, active: bool, cx: &App) -> Stateful<Div> {
        let t = cx.theme();
        let fg = if active { t.foreground } else { t.muted_foreground };
        h_flex()
            .id(id)
            .gap_1p5()
            .items_center()
            .justify_center()
            .px_3()
            .py_1()
            .rounded_md()
            .text_sm()
            .cursor_pointer()
            .text_color(fg)
            .when(active, |d| d.bg(t.background).shadow_sm().font_weight(FontWeight::MEDIUM))
            .when(!active, |d| d.hover(|s| s.text_color(t.foreground)))
            .when_some(icon, |d, i| d.child(Self::icon(i, 15., fg)))
            .child(label.to_string())
    }

    fn seg_bar(cx: &App) -> Div {
        h_flex().gap_1().p_1().rounded_lg().bg(cx.theme().muted)
    }

    fn line_share(&self, name: &str) -> Option<f32> {
        let total: u64 = self
            .active_paths
            .iter()
            .filter_map(|p| self.rates.get(p))
            .map(|r| r.down_bps + r.up_bps)
            .sum();
        if total < 50_000 || !self.active_paths.iter().any(|p| p == name) {
            return None;
        }
        let r = self.rates.get(name)?;
        Some((r.down_bps + r.up_bps) as f32 / total as f32)
    }

    fn welcome(&self) -> bool {
        self.settings.server.trim().is_empty() || self.settings.key.trim().is_empty()
    }

    // ---------- header ----------

    fn render_header(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let t = cx.theme();
        let tab = |id: &'static str, icon: &'static str, label: &str, tb: Tab, cur: Tab| {
            Self::seg(id, Some(icon), label, cur == tb, cx).on_click(cx.listener(move |v, _, _, cx| {
                v.tab = tb;
                cx.notify();
            }))
        };
        h_flex()
            .justify_between()
            .items_center()
            .child(
                h_flex()
                    .gap_2p5()
                    .items_center()
                    .child(
                        div()
                            .size(px(34.))
                            .rounded_lg()
                            .bg(rgb(0x6366f1))
                            .flex()
                            .items_center()
                            .justify_center()
                            .child(Self::icon("icons/shield-check.svg", 19., rgb(0xffffff).into())),
                    )
                    .child(
                        v_flex()
                            .child(div().font_weight(FontWeight::BOLD).child("mqvpn"))
                            .child(div().text_xs().text_color(t.muted_foreground).child("Leitungen bündeln")),
                    ),
            )
            .child(
                Self::seg_bar(cx)
                    .child(tab("tab-ov", "icons/layout-dashboard.svg", "Übersicht", Tab::Overview, self.tab))
                    .child(tab("tab-st", "icons/chart-column.svg", "Statistik", Tab::Stats, self.tab))
                    .child(tab("tab-se", "icons/settings.svg", "Einstellungen", Tab::Settings, self.tab)),
            )
    }

    // ---------- Übersicht ----------

    fn render_welcome(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let t = cx.theme();
        Self::card(cx)
            .items_center()
            .py_8()
            .child(
                div()
                    .size(px(64.))
                    .rounded_full()
                    .bg(rgb(0x6366f1).opacity(0.12))
                    .flex()
                    .items_center()
                    .justify_center()
                    .child(Self::icon("icons/rocket.svg", 30., rgb(0x6366f1).into())),
            )
            .child(div().text_xl().font_weight(FontWeight::SEMIBOLD).child("Willkommen bei mqvpn"))
            .child(
                div()
                    .max_w(px(460.))
                    .text_sm()
                    .text_center()
                    .text_color(t.muted_foreground)
                    .whitespace_normal()
                    .child("mqvpn bündelt WLAN, LAN, USB-Tethering und Mobilfunk zu einem Tunnel. Trag zuerst Server und Schlüssel ein – danach reicht ein Klick auf „Verbinden“."),
            )
            .child(
                Button::new("to-settings")
                    .primary()
                    .with_size(gpui_kit::component::Size::Large)
                    .label("Server einrichten")
                    .on_click(cx.listener(|v, _, _, cx| {
                        v.tab = Tab::Settings;
                        cx.notify();
                    })),
            )
    }

    fn big_rate(label: &str, bps: u64, color: Hsla, cx: &App) -> Div {
        let txt = rate_text(bps);
        let (num, unit) = txt.rsplit_once(' ').map(|(a, b)| (a.to_string(), b.to_string())).unwrap_or((txt.clone(), String::new()));
        v_flex()
            .w(px(150.))
            .child(
                h_flex()
                    .gap_1p5()
                    .items_center()
                    .child(div().size_2().rounded_full().bg(color))
                    .child(div().text_xs().text_color(cx.theme().muted_foreground).child(label.to_string())),
            )
            .child(
                h_flex()
                    .gap_1()
                    .items_baseline()
                    .child(div().text_3xl().font_weight(FontWeight::SEMIBOLD).child(num))
                    .child(div().text_sm().text_color(cx.theme().muted_foreground).child(unit)),
            )
    }

    /// Bars of the last 60 s: download at the bottom, upload stacked on top.
    fn sparkline(&self, down: Hsla, up: Hsla, cx: &App) -> Div {
        let t = cx.theme();
        let max = self.rate_hist.iter().map(|(d, u)| d + u).max().unwrap_or(0).max(1);
        let mut row = h_flex().flex_1().h(px(72.)).items_end().gap(px(2.));
        for _ in self.rate_hist.len()..60 {
            row = row.child(div().flex_1().h(px(2.)).rounded_sm().bg(t.border.opacity(0.6)));
        }
        for &(d, u) in &self.rate_hist {
            let sum = d + u;
            let h = (sum as f32 / max as f32).max(0.03);
            let uf = if sum == 0 { 0.0 } else { u as f32 / sum as f32 };
            row = row.child(
                v_flex()
                    .flex_1()
                    .h(relative(h))
                    .rounded_sm()
                    .overflow_hidden()
                    .child(div().w_full().h(relative(uf)).bg(up))
                    .child(div().w_full().flex_1().bg(down)),
            );
        }
        row
    }

    fn render_hero(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let t = cx.theme();
        let col = self.status_color(cx);
        let running = !matches!(self.state, State::Stopped);
        let connected = self.state == State::Connected;
        let title = state_title(self.state);
        let ready = self.ifaces.iter().filter(|i| i.usable && self.settings.wants(&i.name, i.physical)).count();
        let up = self.active_paths.iter().filter(|p| self.lines.get(*p).is_none_or(|l| l.up)).count();
        let sub = match (&self.session, self.state) {
            (Some(s), State::Connected) => format!(
                "Seit {} · {} · {} {} gebündelt",
                history::fmt_when(s.start_unix),
                history::fmt_duration(s.connected_secs),
                up,
                if up == 1 { "Leitung" } else { "Leitungen" }
            ),
            _ if !self.status_msg.is_empty() && self.status_msg != title => self.status_msg.clone(),
            (_, State::Stopped) => format!("Nicht verbunden · {ready} {} bereit", if ready == 1 { "Leitung" } else { "Leitungen" }),
            _ => "Einen Moment …".into(),
        };
        let tun = self.rates.get(&self.settings.tun_name).filter(|_| connected);
        let (down_c, up_c): (Hsla, Hsla) = (rgb(0x6366f1).into(), rgb(0x38bdf8).into());

        Self::card(cx)
            .child(
                h_flex()
                    .gap_4()
                    .items_center()
                    .child(
                        div()
                            .size(px(60.))
                            .flex_none()
                            .rounded_full()
                            .bg(col.opacity(0.14))
                            .flex()
                            .items_center()
                            .justify_center()
                            .child(Self::icon(self.status_icon(), 30., col)),
                    )
                    .child(
                        v_flex()
                            .flex_1()
                            .gap_0p5()
                            .child(div().text_2xl().font_weight(FontWeight::SEMIBOLD).child(title))
                            .child(div().text_sm().text_color(t.muted_foreground).whitespace_normal().child(sub)),
                    )
                    .when(!running, |d| {
                        d.child(
                            Button::new("connect")
                                .primary()
                                .with_size(gpui_kit::component::Size::Large)
                                .label("Verbinden")
                                .on_click(cx.listener(|v, _, _, cx| v.connect(cx))),
                        )
                    })
                    .when(running, |d| {
                        d.child(
                            Button::new("disconnect")
                                .danger()
                                .with_size(gpui_kit::component::Size::Large)
                                .label("Trennen")
                                .on_click(cx.listener(|v, _, _, cx| v.disconnect(cx))),
                        )
                    }),
            )
            .when(connected, |d| {
                let (dn, upr) = tun.map(|r| (r.down_bps, r.up_bps)).unwrap_or_default();
                d.child(div().h(px(1.)).bg(t.border.opacity(0.6)))
                    .child(
                        h_flex()
                            .gap_4()
                            .items_end()
                            .child(Self::big_rate("Download", dn, down_c, cx))
                            .child(Self::big_rate("Upload", upr, up_c, cx))
                            .child(self.sparkline(down_c, up_c, cx)),
                    )
                    .child(div().text_xs().text_color(t.muted_foreground).child("Verlauf der letzten 60 Sekunden"))
            })
    }

    fn render_lines(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let t = cx.theme();
        let mut card = Self::card(cx).child(
            h_flex()
                .justify_between()
                .items_center()
                .gap_4()
                .child(Self::card_title("icons/route.svg", "Leitungen", "Was eingeschaltet ist, wird gebündelt", cx))
                .child(
                    Switch::new("auto")
                        .checked(self.settings.auto_new)
                        .label("Neue automatisch nutzen")
                        .on_click(cx.listener(|v, on: &bool, _, cx| {
                            v.settings.auto_new = *on;
                            v.settings_changed(cx);
                        })),
                ),
        );
        let failover = self.settings.scheduler == "failover";
        if failover {
            card = card.child(
                div()
                    .text_xs()
                    .text_color(t.muted_foreground)
                    .whitespace_normal()
                    .child("Reserve-Modus: „Haupt“ trägt den Verkehr, „Reserve“ springt nur ein, wenn keine Hauptleitung mehr geht – gut für Mobilfunk mit knappem Datenvolumen."),
            );
        }
        if self.ifaces.is_empty() {
            card = card.child(div().text_sm().text_color(t.muted_foreground).child("Keine Netzwerk-Interfaces gefunden."));
        }
        for (n, i) in self.ifaces.iter().enumerate() {
            let kind = i.kind.label();
            let nth = self.ifaces[..n].iter().filter(|o| o.kind.label() == kind).count();
            let kc = kind_color(kind, nth);
            let wanted = self.settings.wants(&i.name, i.physical);
            let active = self.active_paths.contains(&i.name);
            // what the client says; without word from it (yet) the old way
            let line = self.lines.get(&i.name).filter(|_| active && self.state == State::Connected);
            let out = i.usable && line.is_some_and(|l| !l.up);
            let why = line
                .filter(|_| out)
                .map(|l| l.why.clone().unwrap_or_else(|| "der Server antwortet über diese Leitung nicht, mqvpn versucht es weiter".into()));
            let connecting = matches!(self.state, State::Connecting | State::Reconnecting);
            let (st, st_col) = if active && i.usable && connecting {
                ("verbindet", t.warning)
            } else if out {
                ("nicht im Tunnel", t.warning)
            } else if active && i.usable {
                ("im Tunnel", t.success)
            } else if !i.usable {
                ("offline", t.muted_foreground)
            } else if wanted {
                ("bereit", rgb(0x6366f1).into())
            } else {
                ("aus", t.muted_foreground)
            };
            let r = self.rates.get(&i.name);
            let share = self.line_share(&i.name);
            let name = i.name.clone();
            let physical = i.physical;
            card = card.child(
                v_flex().gap_1().p_3().rounded_lg().bg(t.muted.opacity(0.45)).child(h_flex()
                    .gap_3()
                    .items_center()
                    .child(
                        div()
                            .size(px(40.))
                            .flex_none()
                            .rounded_lg()
                            .bg(kc.opacity(if wanted { 0.16 } else { 0.07 }))
                            .flex()
                            .items_center()
                            .justify_center()
                            .child(Self::icon(Self::kind_icon(kind), 20., if wanted { kc } else { t.muted_foreground })),
                    )
                    .child(
                        v_flex()
                            .w(px(190.))
                            .child(
                                h_flex()
                                    .gap_2()
                                    .items_center()
                                    .child(div().text_sm().font_weight(FontWeight::SEMIBOLD).child(i.name.clone()))
                                    .child(Self::pill(st, st_col)),
                            )
                            .child(
                                div()
                                    .text_xs()
                                    .text_color(t.muted_foreground)
                                    .child(format!("{kind} · {}", i.addrs.first().cloned().unwrap_or_else(|| "keine IP".into()))),
                            ),
                    )
                    .child(
                        v_flex()
                            .flex_1()
                            .gap_1()
                            .child(
                                h_flex()
                                    .justify_between()
                                    .text_xs()
                                    .child(
                                        div()
                                            .font_family("monospace")
                                            .text_color(t.foreground.opacity(0.8))
                                            .child(r.filter(|_| i.usable).map(|r| format!("↓ {}  ↑ {}", rate_text(r.down_bps), rate_text(r.up_bps))).unwrap_or_default()),
                                    )
                                    .child(
                                        div()
                                            .font_weight(FontWeight::MEDIUM)
                                            .child(share.map(|f| format!("{:.0} %", f * 100.0)).unwrap_or_default()),
                                    ),
                            )
                            .child(
                                div()
                                    .w_full()
                                    .h(px(5.))
                                    .rounded_full()
                                    .bg(t.border.opacity(0.6))
                                    .overflow_hidden()
                                    .when_some(share, |d, f| d.child(div().h_full().w(relative(f.max(0.02))).rounded_full().bg(kc))),
                            ),
                    )
                    .when(failover && wanted, |d| {
                        let rname = name.clone();
                        let backup = self.settings.is_backup(&name);
                        d.child(
                            Button::new(("role", n))
                                .outline()
                                .label(if backup { "Reserve" } else { "Haupt" })
                                .on_click(cx.listener(move |v, _, _, cx| {
                                    let b = v.settings.is_backup(&rname);
                                    v.settings.set_backup(&rname, !b);
                                    v.settings_changed(cx);
                                })),
                        )
                    })
                    .child(Switch::new(("line", n)).checked(wanted).on_click(cx.listener(move |v, on: &bool, _, cx| {
                        v.settings.set_wanted(&name, physical, *on);
                        v.settings_changed(cx);
                    }))))
                    .when_some(why, |d, w| {
                        d.child(div().text_xs().whitespace_normal().text_color(t.warning).child(format!("Nicht im Tunnel: {w}")))
                    }),
            );
        }
        card
    }

    // ---------- Statistik ----------

    fn tile(label: &str, value: String, cx: &App) -> Div {
        let t = cx.theme();
        v_flex()
            .flex_1()
            .gap_0p5()
            .p_3()
            .rounded_lg()
            .bg(t.muted.opacity(0.45))
            .child(div().text_xs().text_color(t.muted_foreground).child(label.to_string()))
            .child(div().text_lg().font_weight(FontWeight::SEMIBOLD).child(value))
    }

    fn render_session_card(&self, rec: &SessionRec, live: bool, cx: &App) -> Div {
        let t = cx.theme();
        let lines = rec.lines_sorted();
        let total = rec.lines_total().max(1);
        let (title, sub) = if live {
            ("Aktuelle Sitzung", format!("seit {} · {}", history::fmt_when(rec.start_unix), history::fmt_duration(rec.connected_secs)))
        } else {
            ("Letzte Sitzung", format!("{} · {}", history::fmt_when(rec.start_unix), history::fmt_duration(rec.duration_secs())))
        };
        let mut card = Self::card(cx)
            .child(Self::card_title("icons/gauge.svg", title, &sub, cx))
            .child(
                h_flex()
                    .gap_3()
                    .child(Self::tile("Empfangen", history::fmt_bytes(rec.down), cx))
                    .child(Self::tile("Gesendet", history::fmt_bytes(rec.up), cx))
                    .child(Self::tile("Spitze ↓", rate_text(rec.peak_down_bps), cx))
                    .child(Self::tile("Spitze ↑", rate_text(rec.peak_up_bps), cx)),
            );
        if lines.is_empty() {
            return card.child(div().text_sm().text_color(t.muted_foreground).child("Noch keine Daten pro Leitung"));
        }
        card = card
            .child(div().text_sm().font_weight(FontWeight::MEDIUM).child("Verteilung pro Leitung"))
            .child(Self::split_bar(&lines, 12.));
        for (i, l) in lines.iter().enumerate() {
            let c = line_color(&lines, i);
            card = card.child(
                h_flex()
                    .gap_3()
                    .items_center()
                    .child(
                        div()
                            .size(px(30.))
                            .flex_none()
                            .rounded_md()
                            .bg(c.opacity(0.16))
                            .flex()
                            .items_center()
                            .justify_center()
                            .child(Self::icon(Self::kind_icon(&l.kind), 16., c)),
                    )
                    .child(
                        v_flex()
                            .w(px(160.))
                            .child(div().text_sm().font_weight(FontWeight::MEDIUM).child(l.name.clone()))
                            .child(div().text_xs().text_color(t.muted_foreground).child(l.kind.clone())),
                    )
                    .child(
                        div()
                            .w(px(56.))
                            .text_sm()
                            .font_weight(FontWeight::SEMIBOLD)
                            .child(format!("{:.0} %", l.total() as f64 * 100.0 / total as f64)),
                    )
                    .child(
                        div()
                            .flex_1()
                            .font_family("monospace")
                            .text_xs()
                            .child(format!("↓ {}  ↑ {}", history::fmt_bytes(l.rx), history::fmt_bytes(l.tx))),
                    )
                    .child(
                        div()
                            .font_family("monospace")
                            .text_xs()
                            .text_color(t.muted_foreground)
                            .child(format!("Spitze ↓ {}", rate_text(l.peak_down_bps))),
                    ),
            );
        }
        card
    }

    fn render_stats(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let mut col = v_flex().gap_4();
        let finished: Vec<&SessionRec> = self.history.iter().collect();
        match (&self.session, finished.first()) {
            (Some(s), _) => col = col.child(self.render_session_card(s, true, cx)),
            (None, Some(s)) => col = col.child(self.render_session_card(s, false, cx)),
            (None, None) => {
                let t = cx.theme();
                return col.child(
                    Self::card(cx)
                        .items_center()
                        .py_8()
                        .child(Self::icon("icons/chart-column.svg", 36., t.muted_foreground))
                        .child(div().font_weight(FontWeight::SEMIBOLD).child("Noch keine Sitzung"))
                        .child(
                            div()
                                .text_sm()
                                .text_center()
                                .text_color(t.muted_foreground)
                                .whitespace_normal()
                                .child("Nach dem ersten Verbinden siehst du hier Datenmenge, Spitzenrate und wie sich der Verkehr auf die Leitungen verteilt."),
                        ),
                );
            }
        }

        if !finished.is_empty() {
            let t = cx.theme();
            let all: Vec<SessionRec> = finished.iter().map(|s| (*s).clone()).collect();
            let down: u64 = all.iter().map(|s| s.down).sum();
            let up: u64 = all.iter().map(|s| s.up).sum();
            let kinds = history::by_kind(&all);
            let kind_total: u64 = kinds.iter().map(|(_, b)| b).sum::<u64>().max(1);
            let kinds_txt = kinds
                .iter()
                .map(|(k, b)| format!("{k} {:.0} %", *b as f64 * 100.0 / kind_total as f64))
                .collect::<Vec<_>>()
                .join(" · ");
            let mut list = Self::card(cx).child(Self::card_title(
                "icons/chart-column.svg",
                &format!("Letzte {} Sitzungen", all.len()),
                &format!("Zusammen ↓ {} · ↑ {} · {}", history::fmt_bytes(down), history::fmt_bytes(up), kinds_txt),
                cx,
            ));
            for (n, s) in all.iter().enumerate() {
                let lines = s.lines_sorted();
                list = list
                    .when(n > 0, |d| d.child(div().h(px(1.)).bg(t.border.opacity(0.5))))
                    .child(
                        h_flex()
                            .gap_3()
                            .items_center()
                            .child(
                                v_flex()
                                    .w(px(140.))
                                    .child(div().text_sm().font_weight(FontWeight::MEDIUM).child(history::fmt_when(s.start_unix)))
                                    .child(div().text_xs().text_color(t.muted_foreground).child(history::fmt_duration(s.duration_secs()))),
                            )
                            .child(
                                v_flex()
                                    .w(px(150.))
                                    .child(div().font_family("monospace").text_xs().child(format!("↓ {}  ↑ {}", history::fmt_bytes(s.down), history::fmt_bytes(s.up))))
                                    .child(div().font_family("monospace").text_xs().text_color(t.muted_foreground).child(format!("Spitze ↓ {}", rate_text(s.peak_down_bps)))),
                            )
                            .child(
                                v_flex()
                                    .flex_1()
                                    .gap_1()
                                    .child(Self::split_bar(&lines, 8.))
                                    .child(div().text_xs().text_color(t.muted_foreground).child(Self::shares_text(&lines))),
                            ),
                    );
            }
            col = col.child(list);
        }
        col
    }

    // ---------- Einstellungen ----------

    fn render_settings(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let t = cx.theme();
        let (hint, hint_col) = self.split_hint(cx);
        let (bhint, bhint_col) = self.bypass_hint(cx);
        let (hhint, hhint_col) = self.home_hint(cx);

        let sched = |id: &'static str, label: &str, value: &'static str, cur: &str| {
            Self::seg(id, None, label, cur == value, cx).on_click(cx.listener(move |v, _, _, cx| {
                v.settings.scheduler = value.into();
                v.settings_changed(cx);
            }))
        };
        let theme_seg = |id: &'static str, icon: &'static str, label: &str, value: &'static str, cur: &str| {
            Self::seg(id, Some(icon), label, cur == value, cx).on_click(cx.listener(move |v, _, window, cx| {
                v.settings.theme = value.into();
                apply_theme(value, Some(window), cx);
                let s = v.settings.clone();
                v.app.update(cx, |a, cx| a.set_settings(s, false, cx));
            }))
        };

        let link_row = v_flex()
            .gap_1p5()
            .child(
                h_flex()
                    .gap_3()
                    .items_end()
                    .child(Self::field("Verbindungslink", &self.link, cx))
                    .child(
                        div().flex_none().child(
                            Button::new("link-import")
                                .outline()
                                .icon(IconName::Plus)
                                .label("Übernehmen")
                                .on_click(cx.listener(|v, _, window, cx| v.import_link(window, cx))),
                        ),
                    ),
            )
            .when_some(self.link_msg.clone(), |d, (m, ok)| {
                d.child(div().text_xs().whitespace_normal().text_color(if ok { t.success } else { t.danger }).child(m))
            });
        let server = Self::card(cx)
            .child(Self::card_title("icons/server.svg", "Server", "Wohin der Tunnel geht", cx))
            .child(link_row)
            .child(h_flex().gap_3().child(Self::field("Adresse (host:port)", &self.server, cx)).child(Self::field("Schlüssel", &self.key, cx)))
            .child(h_flex().gap_3().child(Self::field("TLS-Name (optional)", &self.server_name, cx)).child(Self::field("Pin (optional)", &self.pin, cx)))
            .child(Self::toggle_row(
                "Zertifikat nicht prüfen",
                "Nur zum Testen – ohne Prüfung kann sich jemand als dein Server ausgeben.",
                Switch::new("insecure").checked(self.settings.insecure).on_click(cx.listener(|v, on: &bool, _, cx| {
                    v.settings.insecure = *on;
                    let s = v.settings.clone();
                    v.app.update(cx, |a, cx| a.set_settings(s, false, cx));
                })),
                cx,
            ));

        let conn = Self::card(cx)
            .child(Self::card_title("icons/gauge.svg", "Verbindung", "Wie der Verkehr auf die Leitungen verteilt wird", cx))
            .child(
                h_flex()
                    .gap_4()
                    .items_center()
                    .child(
                        v_flex()
                            .flex_1()
                            .min_w_0()
                            .child(div().text_sm().font_weight(FontWeight::MEDIUM).child("Verkehr aufteilen"))
                            .child(div().text_xs().text_color(t.muted_foreground).whitespace_normal().child(match self.settings.scheduler.as_str() {
                                "failover" => "Reserve: nur die Hauptleitungen tragen den Verkehr; Reserve-Leitungen (unter „Leitungen“ markieren) springen ein, wenn keine Hauptleitung mehr geht. Für Downloads muss der Server die Anfrage erlauben (AllowClientScheduler).",
                                "minrtt" => "Niedrige Latenz bevorzugt die schnellste Leitung.",
                                _ => "Durchsatz nutzt alle Leitungen gleichzeitig.",
                            })),
                    )
                    .child(
                        Self::seg_bar(cx)
                            .child(sched("wlb", "Durchsatz", "wlb", &self.settings.scheduler))
                            .child(sched("minrtt", "Niedrige Latenz", "minrtt", &self.settings.scheduler))
                            .child(sched("failover", "Reserve", "failover", &self.settings.scheduler))
                            .flex_none(),
                    ),
            )
            .child(Self::toggle_row(
                "TCP boost",
                "TCP-Verbindungen über alle Leitungen bündeln – bringt meist am meisten.",
                Switch::new("boost").checked(self.settings.tcp_boost).on_click(cx.listener(|v, on: &bool, _, cx| {
                    v.settings.tcp_boost = *on;
                    v.settings_changed(cx);
                })),
                cx,
            ))
            .child(Self::toggle_row(
                "Reorder",
                "UDP/QUIC-Pakete in der richtigen Reihenfolge ausliefern.",
                Switch::new("reorder").checked(self.settings.reorder).on_click(cx.listener(|v, on: &bool, _, cx| {
                    v.settings.reorder = *on;
                    v.settings_changed(cx);
                })),
                cx,
            ))
            .child(Self::toggle_row(
                "Zickige Leitung parken",
                "Wird eine Leitung deutlich langsamer als die anderen oder kommt nichts mehr an (z. B. Hotel-WLAN am Abend), nimmt mqvpn sie für 10–60 s raus und probiert sie dann wieder.",
                Switch::new("health").checked(self.settings.path_health).on_click(cx.listener(|v, on: &bool, _, cx| {
                    v.settings.path_health = *on;
                    v.settings_changed(cx);
                })),
                cx,
            ))
            .child(
                v_flex()
                    .gap_1p5()
                    .child(Self::field("DNS-Server", &self.dns, cx))
                    .when_some(self.typed(cx).dns_problem(), |d, m| {
                        d.child(div().text_xs().text_color(t.warning).whitespace_normal().child(m))
                    }),
            );

        let routing = Self::card(cx)
            .child(Self::card_title("icons/network.svg", "Routing", "Was durch den Tunnel geht – und was nicht", cx))
            .child(Self::toggle_row(
                "Kill-Switch",
                "Sperrt allen Verkehr außerhalb des Tunnels – auch beim Verbinden und Neuverbinden. Nichts läuft am VPN vorbei, aber das lokale Netz ist dann auch nicht erreichbar. Nicht zusammen mit Split-Tunnel oder Ausnahmen.",
                Switch::new("killswitch").checked(self.settings.kill_switch).on_click(cx.listener(|v, on: &bool, _, cx| {
                    v.settings.kill_switch = *on;
                    v.settings_changed(cx);
                })),
                cx,
            ))
            .child(
                v_flex()
                    .gap_1p5()
                    .child(Self::field("Nur diese Netze durch den Tunnel (Split-Tunnel)", &self.split_routes, cx))
                    .child(div().text_xs().text_color(hint_col).whitespace_normal().child(hint)),
            )
            .child(
                v_flex()
                    .gap_1p5()
                    .child(Self::field("Heimnetz immer durch den Tunnel", &self.home_nets, cx))
                    .child(div().text_xs().text_color(hhint_col).whitespace_normal().child(hhint)),
            )
            .child(
                v_flex()
                    .gap_1p5()
                    .child(Self::field("Nie durch den Tunnel (Ausnahmen)", &self.bypass, cx))
                    .child(div().text_xs().text_color(bhint_col).whitespace_normal().child(bhint)),
            );

        let look = Self::card(cx)
            .child(Self::card_title("icons/monitor.svg", "Darstellung & System", "", cx))
            .child(
                h_flex()
                    .gap_4()
                    .items_center()
                    .child(div().flex_1().text_sm().font_weight(FontWeight::MEDIUM).child("Design"))
                    .child(
                        Self::seg_bar(cx)
                            .child(theme_seg("th-sys", "icons/monitor.svg", "System", "system", &self.settings.theme))
                            .child(theme_seg("th-light", "icons/sun.svg", "Hell", "light", &self.settings.theme))
                            .child(theme_seg("th-dark", "icons/moon.svg", "Dunkel", "dark", &self.settings.theme)),
                    ),
            )
            .child(
                h_flex().gap_3().items_end().child(Self::field("Adresse der Server-Oberfläche", &self.web_ui, cx)).child(
                    Button::new("web-ui")
                        .outline()
                        .label("Server verwalten")
                        .disabled(crate::config::web_ui_url(&self.web_ui.read(cx).value()).is_none())
                        .on_click(cx.listener(|v, _, _, cx| v.open_web_ui(cx))),
                ),
            )
            .child(Self::field("mqvpn-Programm", &self.mqvpn_path, cx))
            .child(div().text_xs().text_color(t.muted_foreground).whitespace_normal().child(if crate::update::RELEASE.is_empty() {
                "Version: eigener Build – kein Auto-Update".to_string()
            } else if crate::update::enabled() {
                format!("Version {} · Auto-Update: prüft alle 6 h auf signierte Releases", crate::update::RELEASE)
            } else {
                format!("Version {} · Auto-Update aus (Release ohne Signatur-Schlüssel)", crate::update::RELEASE)
            }))
            .when(crate::update::enabled(), |d| {
                let a = self.app.read(cx);
                let (busy, note) = (a.update_busy(), a.update_note.clone());
                d.child(
                    h_flex()
                        .gap_3()
                        .items_center()
                        .child(
                            Button::new("upd-check")
                                .outline()
                                .label("Nach Updates suchen")
                                .disabled(busy)
                                .on_click(cx.listener(|v, _, _, cx| v.app.update(cx, |a, cx| a.check_update(cx)))),
                        )
                        .child(div().flex_1().min_w_0().text_xs().text_color(t.muted_foreground).whitespace_normal().child(note)),
                )
            })
            .child(
                h_flex().child(
                    Button::new("export")
                        .outline()
                        .label("Konfig als Datei speichern (~/mqvpn-client.conf)")
                        .on_click(cx.listener(|v, _, _, cx| v.export(cx))),
                ),
            );

        v_flex()
            .gap_4()
            .child(server)
            .child(conn)
            .child(routing)
            .child(look)
            .child(self.render_log(cx))
    }

    /// Bar at the bottom of the settings, always in view: state of the tunnel,
    /// what the last click did, and "Übernehmen" for the text fields.
    fn render_apply_bar(&self, cx: &mut Context<Self>) -> Option<Div> {
        let running = !matches!(self.state, State::Stopped);
        let dirty = self.typed(cx) != self.settings;
        if !running && !dirty && self.apply_msg.is_none() {
            return None;
        }
        let t = cx.theme();
        let (text, col) = match &self.apply_msg {
            _ if dirty => ("Geänderte Textfelder sind noch nicht übernommen".to_string(), t.warning),
            Some((m, ok)) => (m.clone(), if *ok { t.success } else { t.danger }),
            None => ("Schalter wirken sofort, Textfelder nach „Übernehmen“".to_string(), t.muted_foreground),
        };
        let detail = Some(self.status_msg.clone()).filter(|m| running && !m.is_empty() && m != state_title(self.state));
        Some(
            h_flex()
                .flex_none()
                .gap_3()
                .items_center()
                .px_6()
                .py_3()
                .border_t_1()
                .border_color(t.border)
                .bg(t.background)
                .child(Self::pill(state_title(self.state), self.status_color(cx)))
                .child(
                    v_flex()
                        .flex_1()
                        .min_w_0()
                        .child(div().text_sm().whitespace_normal().text_color(col).child(text))
                        .when_some(detail, |d, m| d.child(div().text_xs().whitespace_normal().text_color(t.muted_foreground).child(m))),
                )
                .child(
                    div().flex_none().child(
                        Button::new("apply")
                            .primary()
                            .label(if running { "Übernehmen" } else { "Speichern" })
                            .on_click(cx.listener(|v, _, _, cx| v.apply(cx))),
                    ),
                ),
        )
    }

    fn render_log(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let shown = self.show_log;
        let mut s = Self::card(cx).child(
            h_flex()
                .justify_between()
                .items_center()
                .child(Self::card_title("icons/square-terminal.svg", "Protokoll", "Ausgabe von mqvpn – hilfreich bei Problemen", cx))
                .child(
                    Button::new("togglelog")
                        .ghost()
                        .with_size(gpui_kit::component::Size::Small)
                        .label(if shown { "ausblenden" } else { "anzeigen" })
                        .on_click(cx.listener(|v, _, _, cx| {
                            v.show_log = !v.show_log;
                            cx.notify();
                        })),
                ),
        );
        if shown {
            let body = self.log.iter().rev().take(60).rev().cloned().collect::<Vec<_>>().join("\n");
            s = s.child(
                div()
                    .id("log")
                    .h(px(220.))
                    .p_3()
                    .rounded_lg()
                    .bg(cx.theme().muted.opacity(0.5))
                    .overflow_y_scrollbar()
                    .font_family("monospace")
                    .text_xs()
                    .whitespace_normal()
                    .child(if body.is_empty() { "(noch nichts)".to_string() } else { body }),
            );
        }
        s
    }

    /// Live description of the split-tunnel field: what goes through, DNS, clashes.
    fn split_hint(&self, cx: &App) -> (String, Hsla) {
        let text = self.split_routes.read(cx).value().to_string();
        let t = cx.theme();
        let nets = match crate::routes::parse_list(&text) {
            Err(e) => return (e, t.danger),
            Ok(n) if n.is_empty() => return ("Gesamter Verkehr geht durch den Tunnel".into(), t.muted_foreground),
            Ok(n) => n,
        };
        let mut s = self.settings.clone();
        s.split_routes = text;
        s.dns = self.dns.read(cx).value().to_string();
        let dns = s.effective_dns();
        let mut msg = format!(
            "Nur {} durch den Tunnel, alles andere direkt. DNS: {}",
            nets.iter().map(|n| n.to_string()).collect::<Vec<_>>().join(", "),
            if dns.is_empty() { "unverändert (System)".to_string() } else { dns.join(", ") }
        );
        for i in &self.ifaces {
            for a in &i.addrs {
                let Ok(ip) = a.parse::<std::net::IpAddr>() else { continue };
                if let Some(n) = nets.iter().find(|n| n.contains(&ip)) {
                    msg += &format!(
                        "\nAchtung: {n} ist auch dein lokales Netz an {} – Geräte dort wären nur noch über den Tunnel erreichbar.",
                        i.name
                    );
                    return (msg, t.warning);
                }
            }
        }
        (msg, t.muted_foreground)
    }

    fn home_hint(&self, cx: &App) -> (String, Hsla) {
        let t = cx.theme();
        let nets = match crate::routes::parse_list(&self.home_nets.read(cx).value()) {
            Err(e) => return (e, t.danger),
            Ok(n) => n,
        };
        if !self.split_routes.read(cx).value().trim().is_empty() {
            return ("Mit Split-Tunnel ohne Wirkung: dort zählt die Liste darüber".into(), t.muted_foreground);
        }
        if nets.is_empty() {
            return (
                "Nötig, wenn das fremde WLAN dieselben Adressen hat wie dein Netz zu Hause – sonst landen Zugriffe im fremden Netz".into(),
                t.muted_foreground,
            );
        }
        let list = nets.iter().map(|n| n.to_string()).collect::<Vec<_>>().join(", ");
        (
            format!("{list} geht immer in den Tunnel. Geräte mit diesen Adressen im WLAN vor Ort sind dann nicht erreichbar."),
            t.muted_foreground,
        )
    }

    fn bypass_hint(&self, cx: &App) -> (String, Hsla) {
        let t = cx.theme();
        let text = self.bypass.read(cx).value().to_string();
        match crate::bypass::parse_list(&text) {
            Err(e) => (e, t.danger),
            Ok(l) if l.is_empty() => ("Keine Ausnahmen".into(), t.muted_foreground),
            Ok(l) => {
                let split = !self.split_routes.read(cx).value().trim().is_empty();
                let mut m = format!(
                    "{} Eintr{} läuft direkt über die aktuelle Leitung (Default-Route), nicht gebündelt. Hostnamen werden jede Minute neu aufgelöst.",
                    l.len(),
                    if l.len() == 1 { "ag" } else { "äge" }
                );
                if split {
                    m += " Mit Split-Tunnel nur nötig, wenn sich die Einträge mit den Tunnel-Netzen überschneiden.";
                }
                (m, t.muted_foreground)
            }
        }
    }

    /// Horizontal bar: one segment per line, width = share of the bytes.
    fn split_bar(lines: &[history::LineStats], height: f32) -> Div {
        let total: u64 = lines.iter().map(|l| l.total()).sum();
        let mut bar = h_flex().w_full().h(px(height)).rounded_sm().overflow_hidden();
        if total == 0 {
            return bar;
        }
        for (i, l) in lines.iter().enumerate() {
            let f = l.total() as f32 / total as f32;
            if f > 0.0 {
                bar = bar.child(div().h_full().w(relative(f)).bg(line_color(lines, i)));
            }
        }
        bar
    }

    fn shares_text(lines: &[history::LineStats]) -> String {
        let total: u64 = lines.iter().map(|l| l.total()).sum();
        if total == 0 {
            return "keine Daten".into();
        }
        lines
            .iter()
            .filter(|l| l.total() > 0)
            .map(|l| format!("{} {:.0} %", l.name, l.total() as f64 * 100.0 / total as f64))
            .collect::<Vec<_>>()
            .join(" · ")
    }

}

impl Render for MainView {
    fn render(&mut self, _: &mut Window, cx: &mut Context<Self>) -> impl IntoElement {
        let t = cx.theme();
        let page = if t.is_dark() { t.background } else { t.muted.opacity(0.6) };
        let welcome = self.welcome();
        let bar = if self.tab == Tab::Settings { self.render_apply_bar(cx) } else { None };
        let t = cx.theme();
        v_flex().size_full().bg(t.background).text_color(t.foreground).child(div().flex_1().min_h_0().w_full().child(
            div().id("root").size_full().overflow_y_scrollbar().bg(page).child(
                v_flex()
                    .w_full()
                    .max_w(px(880.))
                    .mx_auto()
                    .px_6()
                    .py_5()
                    .gap_4()
                    .child(self.render_header(cx))
                    .when_some(self.render_update(cx), |d, u| d.child(u))
                    .when_some(self.note.clone(), |d, n| {
                        d.child(
                            h_flex()
                                .gap_2()
                                .items_center()
                                .px_4()
                                .py_2p5()
                                .rounded_xl()
                                .bg(cx.theme().warning.opacity(0.12))
                                .text_sm()
                                .child(Self::icon("icons/info.svg", 16., cx.theme().warning))
                                .child(div().flex_1().min_w_0().whitespace_normal().child(n)),
                        )
                    })
                    .when(self.tab == Tab::Overview, |d| {
                        d.when(welcome && self.state == State::Stopped, |d| d.child(self.render_welcome(cx)))
                            .when(!welcome || self.state != State::Stopped, |d| d.child(self.render_hero(cx)))
                            .child(self.render_lines(cx))
                    })
                    .when(self.tab == Tab::Stats, |d| d.child(self.render_stats(cx)))
                    .when(self.tab == Tab::Settings, |d| d.child(self.render_settings(cx))),
            ),
        ))
        .when_some(bar, |d, b| d.child(b))
    }
}
