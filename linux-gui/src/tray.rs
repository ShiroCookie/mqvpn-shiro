//! Tray icon (StatusNotifierItem over D-Bus: KDE natively, GNOME with the
//! AppIndicator extension). Runs on ksni's own thread; menu clicks come back
//! to the GUI through a channel.

use crate::supervisor::State;
use ksni::blocking::TrayMethods;
use ksni::menu::{MenuItem, StandardItem};
use ksni::{Icon, ToolTip};
use std::sync::mpsc::Sender;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TrayCmd {
    ShowWindow,
    Connect,
    Disconnect,
    Quit,
}

#[derive(Debug, Clone, PartialEq)]
pub struct TrayInfo {
    pub state: State,
    pub title: String,
    pub lines: Vec<String>,
}

pub struct MqTray {
    pub info: TrayInfo,
    tx: Sender<TrayCmd>,
}

pub type TrayHandle = ksni::blocking::Handle<MqTray>;

pub fn spawn(tx: Sender<TrayCmd>) -> Option<TrayHandle> {
    let tray = MqTray {
        info: TrayInfo { state: State::Stopped, title: "Getrennt".into(), lines: vec![] },
        tx,
    };
    match tray.spawn() {
        Ok(h) => Some(h),
        Err(e) => {
            eprintln!("mqvpn-gui: kein Tray verfügbar ({e}) – Fenster schließen beendet das Programm");
            None
        }
    }
}

impl ksni::Tray for MqTray {
    fn id(&self) -> String {
        "mqvpn-gui".into()
    }
    fn title(&self) -> String {
        "mqvpn".into()
    }
    fn category(&self) -> ksni::Category {
        ksni::Category::Communications
    }
    fn icon_pixmap(&self) -> Vec<Icon> {
        [22, 32, 48, 64].iter().map(|s| icon(*s, self.info.state)).collect()
    }
    fn tool_tip(&self) -> ToolTip {
        ToolTip {
            title: format!("mqvpn – {}", self.info.title),
            description: self.info.lines.join("\n"),
            ..Default::default()
        }
    }
    fn activate(&mut self, _x: i32, _y: i32) {
        let _ = self.tx.send(TrayCmd::ShowWindow);
    }
    fn menu(&self) -> Vec<MenuItem<Self>> {
        let running = !matches!(self.info.state, State::Stopped);
        let mut m: Vec<MenuItem<Self>> = vec![StandardItem {
            label: format!("mqvpn – {}", self.info.title),
            enabled: false,
            ..Default::default()
        }
        .into()];
        for l in &self.info.lines {
            m.push(StandardItem { label: l.replace('_', "__"), enabled: false, ..Default::default() }.into());
        }
        m.push(MenuItem::Separator);
        m.push(if running {
            StandardItem {
                label: "Trennen".into(),
                icon_name: "network-disconnect".into(),
                activate: Box::new(|t: &mut Self| {
                    let _ = t.tx.send(TrayCmd::Disconnect);
                }),
                ..Default::default()
            }
            .into()
        } else {
            StandardItem {
                label: "Verbinden".into(),
                icon_name: "network-connect".into(),
                activate: Box::new(|t: &mut Self| {
                    let _ = t.tx.send(TrayCmd::Connect);
                }),
                ..Default::default()
            }
            .into()
        });
        m.push(
            StandardItem {
                label: "Fenster öffnen".into(),
                activate: Box::new(|t: &mut Self| {
                    let _ = t.tx.send(TrayCmd::ShowWindow);
                }),
                ..Default::default()
            }
            .into(),
        );
        m.push(MenuItem::Separator);
        m.push(
            StandardItem {
                label: "Beenden".into(),
                icon_name: "application-exit".into(),
                activate: Box::new(|t: &mut Self| {
                    let _ = t.tx.send(TrayCmd::Quit);
                }),
                ..Default::default()
            }
            .into(),
        );
        m
    }
}

fn state_rgb(s: State) -> (u8, u8, u8) {
    match s {
        State::Connected => (0x22, 0xc5, 0x5e),
        State::Connecting | State::Reconnecting | State::Waiting => (0xf5, 0x9e, 0x0b),
        State::Error => (0xef, 0x44, 0x44),
        State::Stopped => (0x9c, 0xa3, 0xaf),
    }
}

/// Distance from p to the segment a–b.
fn seg_dist(p: (f32, f32), a: (f32, f32), b: (f32, f32)) -> f32 {
    let (dx, dy) = (b.0 - a.0, b.1 - a.1);
    let t = (((p.0 - a.0) * dx + (p.1 - a.1) * dy) / (dx * dx + dy * dy)).clamp(0.0, 1.0);
    let (cx, cy) = (a.0 + t * dx, a.1 + t * dy);
    ((p.0 - cx).powi(2) + (p.1 - cy).powi(2)).sqrt()
}

/// Round badge in the state colour with a white "two lines merge into one"
/// mark (bonding). ARGB32, network byte order.
pub fn icon(size: i32, state: State) -> Icon {
    let s = size as f32;
    let (r, g, b) = state_rgb(state);
    let c = s / 2.0;
    let radius = s / 2.0 - 0.5;
    let (l, m, rr) = (s * 0.27, s * 0.52, s * 0.76);
    let (top, bot) = (s * 0.32, s * 0.68);
    let w = (s * 0.075).max(1.2);
    let dot = s * 0.085;
    let mut data = Vec::with_capacity((size * size * 4) as usize);
    for y in 0..size {
        for x in 0..size {
            let p = (x as f32 + 0.5, y as f32 + 0.5);
            let d_circle = ((p.0 - c).powi(2) + (p.1 - c).powi(2)).sqrt() - radius;
            let alpha = (0.5 - d_circle).clamp(0.0, 1.0);
            // white mark: two inputs → merge point → output
            let d_mark = [
                seg_dist(p, (l, top), (m, c)),
                seg_dist(p, (l, bot), (m, c)),
                seg_dist(p, (m, c), (rr, c)),
            ]
            .into_iter()
            .fold(f32::MAX, f32::min)
                - w;
            let d_dots = [(l, top), (l, bot), (rr, c)]
                .into_iter()
                .map(|q| ((p.0 - q.0).powi(2) + (p.1 - q.1).powi(2)).sqrt() - dot)
                .fold(f32::MAX, f32::min);
            let white = (0.5 - d_mark.min(d_dots)).clamp(0.0, 1.0);
            let mix = |base: u8| (base as f32 * (1.0 - white) + 255.0 * white).round() as u8;
            data.extend_from_slice(&[(alpha * 255.0).round() as u8, mix(r), mix(g), mix(b)]);
        }
    }
    Icon { width: size, height: size, data }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn icon_shape() {
        let i = icon(32, State::Connected);
        assert_eq!(i.data.len(), 32 * 32 * 4);
        let px = |x: usize, y: usize| &i.data[(y * 32 + x) * 4..(y * 32 + x) * 4 + 4];
        assert_eq!(px(0, 0)[0], 0); // corner transparent
        assert_eq!(px(16, 3), &[255, 0x22, 0xc5, 0x5e]); // badge colour, above the mark
        assert_eq!(px(23, 16)[1..], [255, 255, 255]); // white output line
    }
}
