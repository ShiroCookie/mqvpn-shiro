mod bypass;
mod client;
mod config;
mod gui;
mod ifaces;
mod routes;
mod supervisor;

use gpui_kit::*;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    match args.get(1).map(String::as_str) {
        Some("supervise") => std::process::exit(supervisor::run()),
        Some("--print-config") => {
            let s = config::load();
            let list = ifaces::list();
            print!("{}", s.to_ini(&supervisor::desired(&s, &list)));
            return;
        }
        Some("-h" | "--help") => {
            println!("mqvpn-gui            GUI starten\nmqvpn-gui --print-config   Client-Konfig der gespeicherten Einstellungen ausgeben");
            return;
        }
        _ => {}
    }

    gpui_kit::application().with_assets(gpui_kit::assets::Assets).run(|cx: &mut App| {
        gpui_kit::init(cx);
        let bounds = Bounds::centered(None, size(px(760.), px(860.)), cx);
        let options = WindowOptions {
            window_bounds: Some(WindowBounds::Windowed(bounds)),
            titlebar: Some(TitlebarOptions { title: Some("mqvpn".into()), ..Default::default() }),
            app_id: Some("mqvpn-gui".into()),
            ..Default::default()
        };
        gpui_kit::open_window(options, cx, |window, cx| cx.new(|cx| gui::MainView::new(window, cx)))
            .expect("Fenster konnte nicht geöffnet werden");
        cx.on_window_closed(|cx, _| {
            if cx.windows().is_empty() {
                cx.quit();
            }
        })
        .detach();
    });
}
