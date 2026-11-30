//! The window: server settings, interface list with live rates, connect.
//! It mirrors [AppState] (which outlives it) and sends changes back to it.

use crate::config::Settings;
use crate::ifaces::Iface;
use crate::state::{rate_text, state_title, AppState, Rate};
use crate::supervisor::State;
use gpui_kit::component::button::*;
use gpui_kit::component::checkbox::Checkbox;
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
    bypass: Entity<InputState>,
    show_log: bool,

    // mirror of AppState, refreshed whenever it changes
    settings: Settings,
    ifaces: Vec<Iface>,
    rates: HashMap<String, Rate>,
    state: State,
    status_msg: String,
    active_paths: Vec<String>,
    log: VecDeque<String>,
    note: Option<String>,
    _subs: Vec<Subscription>,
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
        let mqvpn_path = input(&s.mqvpn_path, "/usr/local/bin/mqvpn", false, window, cx);
        let bypass = input(&s.bypass, "z. B. WireGuard-Endpoint: wg.example.de, 203.0.113.50", false, window, cx);
        let split_routes = input(&s.split_routes, "leer = gesamter Verkehr · z. B. 192.168.178.0/24, 10.20.0.0/16", false, window, cx);

        let subs = vec![
            cx.observe(&app, |v, _, cx| {
                v.sync(cx);
                cx.notify();
            }),
            // desktop switched light/dark
            cx.observe_window_appearance(window, |v, window, cx| {
                if v.settings.theme == "system" {
                    Theme::sync_system_appearance(Some(window), cx);
                }
            }),
        ];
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
            bypass,
            show_log: false,
            settings: s,
            ifaces: Vec::new(),
            rates: HashMap::new(),
            state: State::Stopped,
            status_msg: String::new(),
            active_paths: Vec::new(),
            log: VecDeque::new(),
            note: None,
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
        self.log = a.log.clone();
        self.note = a.note.clone();
    }

    /// Text fields + toggles → AppState (saved).
    fn collect(&mut self, cx: &mut Context<Self>) {
        let v = |e: &Entity<InputState>| e.read(cx).value().trim().to_string();
        let mut s = self.settings.clone();
        s.server = v(&self.server);
        s.key = v(&self.key);
        s.server_name = v(&self.server_name);
        s.pin = v(&self.pin);
        s.dns = v(&self.dns);
        s.mqvpn_path = v(&self.mqvpn_path);
        s.split_routes = v(&self.split_routes);
        s.bypass = v(&self.bypass);
        self.settings = s.clone();
        self.app.update(cx, |a, cx| a.set_settings(s, false, cx));
    }

    fn connect(&mut self, cx: &mut Context<Self>) {
        self.collect(cx);
        self.app.update(cx, |a, cx| a.connect(cx));
    }

    fn disconnect(&mut self, cx: &mut Context<Self>) {
        self.app.update(cx, |a, cx| a.disconnect(cx));
    }

    /// Interface/option toggles take effect right away while running.
    fn settings_changed(&mut self, cx: &mut Context<Self>) {
        let s = self.settings.clone();
        self.app.update(cx, |a, cx| a.set_settings(s, true, cx));
    }

    fn export(&mut self, cx: &mut Context<Self>) {
        self.collect(cx);
        self.app.update(cx, |a, cx| a.export(cx));
    }

    fn status_color(&self, cx: &App) -> Hsla {
        let t = cx.theme();
        match self.state {
            State::Connected => t.success,
            State::Connecting | State::Reconnecting | State::Waiting => t.warning,
            State::Error => t.danger,
            State::Stopped => t.muted_foreground,
        }
    }

    fn field(label: &str, input: &Entity<InputState>, cx: &App) -> Div {
        v_flex()
            .gap_1()
            .flex_1()
            .child(div().text_xs().text_color(cx.theme().muted_foreground).child(label.to_string()))
            .child(Input::new(input))
    }

    fn section(title: &str, cx: &App) -> Div {
        v_flex()
            .gap_2()
            .p_3()
            .rounded_lg()
            .border_1()
            .border_color(cx.theme().border)
            .child(div().text_sm().font_weight(FontWeight::SEMIBOLD).child(title.to_string()))
    }

    fn render_header(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let running = !matches!(self.state, State::Stopped);
        let tun = self.rates.get(&self.settings.tun_name).filter(|_| self.state == State::Connected);
        let rates = tun
            .map(|r| format!("↓ {}   ↑ {}", rate_text(r.down_bps), rate_text(r.up_bps)))
            .unwrap_or_default();
        let title = state_title(self.state);
        h_flex()
            .gap_3()
            .items_center()
            .child(div().size_3().rounded_full().bg(self.status_color(cx)))
            .child(
                v_flex()
                    .flex_1()
                    .child(div().font_weight(FontWeight::SEMIBOLD).child(title))
                    .when(!self.status_msg.is_empty() && self.status_msg != title, |d| {
                        d.child(div().text_xs().text_color(cx.theme().muted_foreground).child(self.status_msg.clone()))
                    }),
            )
            .child(div().font_family("monospace").text_sm().child(rates))
            .when(running, |d| {
                d.child(Button::new("apply").outline().label("Übernehmen").on_click(cx.listener(|v, _, _, cx| v.connect(cx))))
                    .child(Button::new("disconnect").danger().label("Trennen").on_click(cx.listener(|v, _, _, cx| v.disconnect(cx))))
            })
            .when(!running, |d| {
                d.child(Button::new("connect").primary().label("Verbinden").on_click(cx.listener(|v, _, _, cx| v.connect(cx))))
            })
    }

    fn render_ifaces(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let total_link: u64 = self
            .ifaces
            .iter()
            .filter(|i| self.active_paths.contains(&i.name))
            .filter_map(|i| self.rates.get(&i.name))
            .map(|r| r.down_bps + r.up_bps)
            .sum();
        let mut list = Self::section("Interfaces", cx).child(
            Switch::new("auto")
                .checked(self.settings.auto_new)
                .label("Neue Interfaces automatisch nutzen (z. B. USB-Tethering einstecken)")
                .on_click(cx.listener(|v, on: &bool, _, cx| {
                    v.settings.auto_new = *on;
                    v.settings_changed(cx);
                })),
        );
        if self.ifaces.is_empty() {
            list = list.child(div().text_sm().text_color(cx.theme().muted_foreground).child("Keine Interfaces gefunden"));
        }
        for (n, i) in self.ifaces.iter().enumerate() {
            let wanted = self.settings.wants(&i.name, i.physical);
            let active = self.active_paths.contains(&i.name);
            let r = self.rates.get(&i.name);
            let share = r
                .filter(|_| active && total_link > 50_000)
                .map(|r| format!("{:>3.0} %", (r.down_bps + r.up_bps) as f64 * 100.0 / total_link as f64))
                .unwrap_or_default();
            let (state_txt, state_col) = if active && i.usable {
                ("im Tunnel", cx.theme().success)
            } else if i.usable {
                ("bereit", cx.theme().foreground)
            } else {
                ("ohne Verbindung", cx.theme().muted_foreground)
            };
            let name = i.name.clone();
            let physical = i.physical;
            list = list.child(
                h_flex()
                    .gap_3()
                    .items_center()
                    .py_1()
                    .child(
                        Checkbox::new(("iface", n))
                            .checked(wanted)
                            .on_click(cx.listener(move |v, on: &bool, _, cx| {
                                v.settings.set_wanted(&name, physical, *on);
                                v.settings_changed(cx);
                            })),
                    )
                    .child(
                        v_flex()
                            .w(px(190.))
                            .child(div().text_sm().font_weight(FontWeight::MEDIUM).child(i.name.clone()))
                            .child(
                                div()
                                    .text_xs()
                                    .text_color(cx.theme().muted_foreground)
                                    .child(format!("{} · {}", i.kind.label(), i.addrs.first().cloned().unwrap_or_else(|| "keine IP".into()))),
                            ),
                    )
                    .child(div().w(px(110.)).text_xs().text_color(state_col).child(state_txt))
                    .child(
                        div()
                            .flex_1()
                            .font_family("monospace")
                            .text_xs()
                            .child(r.map(|r| format!("↓ {}  ↑ {}", rate_text(r.down_bps), rate_text(r.up_bps))).unwrap_or_default()),
                    )
                    .child(div().w(px(48.)).font_family("monospace").text_xs().child(share)),
            );
        }
        list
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

    fn render_options(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let (hint, hint_col) = self.split_hint(cx);
        let (bhint, bhint_col) = self.bypass_hint(cx);
        let sched = |id: &'static str, label: &'static str, value: &'static str, cur: &str| {
            let b = Button::new(id).label(label).with_size(gpui_kit::component::Size::Small);
            let b = if cur == value { b.primary() } else { b.outline() };
            b.on_click(cx.listener(move |v, _, _, cx| {
                v.settings.scheduler = value.into();
                v.settings_changed(cx);
            }))
        };
        let theme_btn = |id: &'static str, label: &'static str, value: &'static str, cur: &str| {
            let b = Button::new(id).label(label).with_size(gpui_kit::component::Size::Small);
            let b = if cur == value { b.primary() } else { b.outline() };
            b.on_click(cx.listener(move |v, _, window, cx| {
                v.settings.theme = value.into();
                apply_theme(value, Some(window), cx);
                let s = v.settings.clone();
                v.app.update(cx, |a, cx| a.set_settings(s, false, cx));
            }))
        };
        Self::section("Optionen", cx)
            .child(
                h_flex()
                    .gap_2()
                    .items_center()
                    .child(div().text_sm().w(px(170.)).child("Darstellung"))
                    .child(theme_btn("th-sys", "System", "system", &self.settings.theme))
                    .child(theme_btn("th-light", "Hell", "light", &self.settings.theme))
                    .child(theme_btn("th-dark", "Dunkel", "dark", &self.settings.theme)),
            )
            .child(
                h_flex()
                    .gap_2()
                    .items_center()
                    .child(div().text_sm().w(px(170.)).child("Verkehr aufteilen"))
                    .child(sched("wlb", "Durchsatz (wlb)", "wlb", &self.settings.scheduler))
                    .child(sched("minrtt", "Niedrige Latenz (minrtt)", "minrtt", &self.settings.scheduler)),
            )
            .child(
                Switch::new("boost")
                    .checked(self.settings.tcp_boost)
                    .label("TCP boost (TCP über alle Pfade bündeln)")
                    .on_click(cx.listener(|v, on: &bool, _, cx| {
                        v.settings.tcp_boost = *on;
                        v.settings_changed(cx);
                    })),
            )
            .child(
                Switch::new("reorder")
                    .checked(self.settings.reorder)
                    .label("Reorder (UDP/QUIC in Reihenfolge liefern)")
                    .on_click(cx.listener(|v, on: &bool, _, cx| {
                        v.settings.reorder = *on;
                        v.settings_changed(cx);
                    })),
            )
            .child(h_flex().gap_3().child(Self::field("DNS", &self.dns, cx)).child(Self::field("mqvpn-Programm", &self.mqvpn_path, cx)))
            .child(Self::field("Nur diese Netze durch den Tunnel (Split-Tunnel)", &self.split_routes, cx))
            .child(div().text_xs().text_color(hint_col).whitespace_normal().child(hint))
            .child(Self::field("Nie durch den Tunnel (Ausnahmen)", &self.bypass, cx))
            .child(div().text_xs().text_color(bhint_col).whitespace_normal().child(bhint))
    }

    fn render_log(&self, cx: &mut Context<Self>) -> impl IntoElement {
        let shown = self.show_log;
        let mut s = v_flex().gap_2().p_3().rounded_lg().border_1().border_color(cx.theme().border).child(
            h_flex()
                .justify_between()
                .items_center()
                .child(div().text_sm().font_weight(FontWeight::SEMIBOLD).child("Protokoll"))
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
                    .overflow_y_scrollbar()
                    .font_family("monospace")
                    .text_xs()
                    .whitespace_normal()
                    .child(if body.is_empty() { "(noch nichts)".to_string() } else { body }),
            );
        }
        s
    }
}

impl Render for MainView {
    fn render(&mut self, _: &mut Window, cx: &mut Context<Self>) -> impl IntoElement {
        let insecure = self.settings.insecure;
        let server = Self::section("Server", cx)
            .child(h_flex().gap_3().child(Self::field("Adresse (host:port)", &self.server, cx)).child(Self::field("Schlüssel", &self.key, cx)))
            .child(h_flex().gap_3().child(Self::field("TLS-Name (optional)", &self.server_name, cx)).child(Self::field("Pin (optional)", &self.pin, cx)))
            .child(
                Switch::new("insecure")
                    .checked(insecure)
                    .label("Zertifikat nicht prüfen (nur zum Testen)")
                    .on_click(cx.listener(|v, on: &bool, _, cx| {
                        v.settings.insecure = *on;
                        let s = v.settings.clone();
                        v.app.update(cx, |a, cx| a.set_settings(s, false, cx));
                    })),
            );

        div()
            .id("root")
            .size_full()
            .overflow_y_scrollbar()
            .bg(cx.theme().background)
            .text_color(cx.theme().foreground)
            .child(
                v_flex()
                    .p_4()
                    .gap_3()
                    .child(self.render_header(cx))
                    .when_some(self.note.clone(), |d, n| {
                        d.child(
                            div()
                                .p_2()
                                .rounded_md()
                                .bg(cx.theme().muted)
                                .text_sm()
                                .child(n),
                        )
                    })
                    .child(server)
                    .child(self.render_ifaces(cx))
                    .child(self.render_options(cx))
                    .child(
                        h_flex().gap_2().child(
                            Button::new("export")
                                .outline()
                                .label("Konfig als Datei speichern (~/mqvpn-client.conf)")
                                .on_click(cx.listener(|v, _, _, cx| v.export(cx))),
                        ),
                    )
                    .child(self.render_log(cx)),
            )
    }
}
