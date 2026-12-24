mod bypass;
mod client;
mod config;
mod embedded;
mod update;
mod guard;
mod gui;
mod history;
mod ifaces;
mod routes;
mod single;
mod state;
mod supervisor;
mod tray;

use gpui_kit::*;
use state::AppState;
use std::sync::mpsc;
use std::time::Duration;
use tray::TrayCmd;

fn window_options(cx: &App) -> WindowOptions {
    let bounds = Bounds::centered(None, size(px(860.), px(900.)), cx);
    WindowOptions {
        window_bounds: Some(WindowBounds::Windowed(bounds)),
        titlebar: Some(TitlebarOptions { title: Some("mqvpn".into()), ..Default::default() }),
        app_id: Some("mqvpn-gui".into()),
        ..Default::default()
    }
}

/// Brings the window to the front, or opens a new one over the same state.
fn show_window(app: &Entity<AppState>, cx: &mut App) {
    if let Some(h) = app.read(cx).window {
        if h.update(cx, |_, window, _| window.activate_window()).is_ok() {
            return;
        }
    }
    let state = app.clone();
    match gpui_kit::open_window(window_options(cx), cx, move |window, cx| {
        cx.new(|cx| gui::MainView::new(state, window, cx))
    }) {
        Ok((handle, _)) => app.update(cx, |a, _| a.window = Some(handle)),
        Err(e) => eprintln!("mqvpn-gui: Fenster: {e}"),
    }
}

fn quit(app: &Entity<AppState>, cx: &mut App) {
    app.update(cx, |a, _| a.shutdown());
    cx.quit();
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    match args.get(1).map(String::as_str) {
        Some("supervise") => std::process::exit(supervisor::run()),
        Some("--verify-update") => {
            let (Some(p), Some(sg)) = (args.get(2), args.get(3)) else {
                eprintln!("Aufruf: mqvpn-gui --verify-update PAKET.tar.gz PAKET.tar.gz.sig");
                std::process::exit(2);
            };
            match update::verify_files(p, sg) {
                Ok(()) => println!("Signatur gültig"),
                Err(e) => {
                    eprintln!("{e}");
                    std::process::exit(1);
                }
            }
            return;
        }
        Some("--check-update") => {
            if !update::enabled() {
                println!("Auto-Update aus (eigener Build oder Release ohne Signatur-Schlüssel)");
                return;
            }
            match update::check() {
                Ok(Some(a)) => println!("Update verfügbar: {} ({})", a.tag, a.url),
                Ok(None) => println!("aktuell: {}", update::RELEASE),
                Err(e) => {
                    eprintln!("{e}");
                    std::process::exit(1);
                }
            }
            return;
        }
        Some("--release-tag") => {
            println!("{}", update::RELEASE);
            return;
        }
        Some("--print-config") => {
            let s = config::load();
            let list = ifaces::list();
            print!("{}", s.to_ini(&supervisor::desired(&s, &list)));
            return;
        }
        Some("-h" | "--help") => {
            println!(
                "mqvpn-gui                  GUI starten\n\
                 mqvpn-gui --tray           nur im Tray starten (Fenster per Klick aufs Icon)\n\
                 mqvpn-gui --connect        beim Start gleich verbinden\n\
                 mqvpn-gui --print-config   Client-Konfig der gespeicherten Einstellungen ausgeben\n\
                 mqvpn-gui --release-tag    Release dieses Builds ausgeben (leer = eigener Build)"
            );
            return;
        }
        _ => {}
    }
    let start_hidden = args.iter().any(|a| a == "--tray");
    // after an update: reconnect when the old instance was connected
    let auto_connect = args.iter().any(|a| a == "--connect");

    let wish = if auto_connect { "connect" } else if start_hidden { "none" } else { "show" };
    let listener = match single::start(wish, args.iter().any(|a| a == "--replace")) {
        single::Start::First(l) => l,
        single::Start::Handed => {
            println!("mqvpn-gui läuft schon");
            return;
        }
    };

    gpui_kit::application()
        .with_assets(AppAssets)
        .with_quit_mode(QuitMode::Explicit)
        .run(move |cx: &mut App| {
        gpui_kit::init(cx);

        let (tx, rx) = mpsc::channel::<TrayCmd>();
        if let Some(l) = listener {
            single::listen(l, tx.clone());
        }
        let tray = tray::spawn(tx);
        let has_tray = tray.is_some();
        let app = cx.new(|cx| AppState::new(tray, cx));

        // tray clicks → app (ksni runs on its own thread)
        let a = app.clone();
        cx.spawn(async move |cx: &mut AsyncApp| loop {
            cx.background_executor().timer(Duration::from_millis(150)).await;
            while let Ok(cmd) = rx.try_recv() {
                let a = a.clone();
                let _ = cx.update(move |cx| match cmd {
                    TrayCmd::ShowWindow => show_window(&a, cx),
                    TrayCmd::Connect => {
                        if a.read(cx).settings.problems().is_empty() {
                            a.update(cx, |s, cx| s.connect(cx));
                        } else {
                            show_window(&a, cx); // settings incomplete: show why
                            a.update(cx, |s, cx| s.connect(cx));
                        }
                    }
                    TrayCmd::Disconnect => a.update(cx, |s, cx| s.disconnect(cx)),
                    TrayCmd::Quit => quit(&a, cx),
                });
            }
        })
        .detach();

        // closing the window: keep running in the tray; without tray: quit
        let a = app.clone();
        cx.on_window_closed(move |cx, _| {
            if cx.windows().is_empty() {
                a.update(cx, |s, _| s.window = None);
                if !has_tray {
                    quit(&a, cx);
                }
            }
        })
        .detach();

        if auto_connect && app.read(cx).settings.problems().is_empty() {
            app.update(cx, |s, cx| s.connect(cx));
        }

        if !(start_hidden && has_tray) {
            show_window(&app, cx);
        } else {
            // follow the desktop theme even before the first window
            gui::apply_theme(&app.read(cx).settings.theme.clone(), None, cx);
        }
    });
}

// The default bundle has only the component icons; these are the extra
// Lucide icons the window uses (line kinds, status, tabs).
gpui_kit::assets::icon_assets!(
    ExtraIcons,
    [Wifi, Cable, Usb, Smartphone, Network, ShieldCheck, Shield, ShieldAlert, ShieldEllipsis, Power, ChartColumn, Server, Route, Rocket, Gauge, Monitor, Download, Link]
);

struct AppAssets;

impl AssetSource for AppAssets {
    fn load(&self, path: &str) -> Result<Option<std::borrow::Cow<'static, [u8]>>> {
        if let Some(b) = ExtraIcons.load(path)? {
            return Ok(Some(b));
        }
        gpui_kit::assets::Assets.load(path)
    }
    fn list(&self, path: &str) -> Result<Vec<SharedString>> {
        let mut v = gpui_kit::assets::Assets.list(path)?;
        v.extend(ExtraIcons.list(path)?);
        v.sort();
        v.dedup();
        Ok(v)
    }
}
