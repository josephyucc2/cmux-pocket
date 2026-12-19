use cmux_pocket_cmux::{CmuxBackend, MockCmuxBackend};
use cmux_pocket_protocol::{RenderGridFrame, RowSpan};

fn custom() -> RenderGridFrame {
    let mut f = RenderGridFrame::new("surf-main-1", 7, 10, 3);
    f.row_spans = vec![RowSpan::new(0, 0, 0, "override")];
    f.scrollback_rows = Some(1);
    f.scrollback_spans = Some(vec![RowSpan::new(0, 0, 0, "old")]);
    f
}

#[tokio::test]
async fn override_is_served_and_scrollback_stripped_when_not_requested() {
    let b = MockCmuxBackend::new();
    let plain = b.get_snapshot("surf-main-1", 500).await.unwrap();
    assert_ne!(plain.state_seq, 7);

    b.set_frame_override("surf-main-1", Some(custom()));
    let f = b.get_snapshot("surf-main-1", 500).await.unwrap();
    assert_eq!((f.state_seq, f.columns), (7, 10));
    assert!(f.scrollback_spans.is_some());
    let f = b.get_snapshot("surf-main-1", 0).await.unwrap();
    assert!(f.scrollback_rows.is_none() && f.scrollback_spans.is_none());
    assert_eq!(b.handle_scroll("surf-main-1", 1.0, 0, 0).await.unwrap().state_seq, 7);
    assert_eq!(b.read_screen_fallback("surf-main-1").await.unwrap().state_seq, 7);
    // other surfaces untouched
    assert_ne!(b.get_snapshot("surf-main-2", 0).await.unwrap().state_seq, 7);

    b.set_frame_override("surf-main-1", None);
    assert_eq!(b.get_snapshot("surf-main-1", 500).await.unwrap(), plain);
}
