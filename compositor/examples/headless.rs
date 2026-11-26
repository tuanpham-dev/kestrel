//! Runs the compositor with the headless backend on $XDG_RUNTIME_DIR/<name> (default
//! kestrel-test-0) and prints a line per presented scene. For trying real clients on a PC.
use kestrel_compositor::{backend::headless::Headless, Server};
use std::time::Duration;

fn main() {
    let name = std::env::args().nth(1).unwrap_or_else(|| "kestrel-test-0".into());
    let (backend, record) = Headless::new(1280, 800);
    let mut server = Server::new(Box::new(backend)).unwrap();
    server.listen(&name).unwrap();
    eprintln!("listening on {name}");
    let mut seen = 0;
    let mut last_n = usize::MAX;
    loop {
        server.dispatch(Some(Duration::from_millis(16))).unwrap();
        let r = record.lock().unwrap();
        if r.scenes.len() != seen {
            seen = r.scenes.len();
            let s = r.scenes.last().unwrap();
            if seen % 60 == 1 || s.layers.len() != last_n {
                last_n = s.layers.len();
                eprintln!("scene {seen}: {:?}", s.layers.iter().map(|l| (l.dst, l.kind.clone())).collect::<Vec<_>>());
            }
        }
    }
}
