import math
from pathlib import Path
import unittest

from decision_logic import CameraCalibration, DecisionConfig, DecisionEngine


def config(**overrides):
    return DecisionConfig(**overrides)


def camera(**overrides):
    return CameraCalibration(**(dict(width=360, height=640, fx=400, fy=400, cx=180, cy=320) | overrides))


def detection(distance=3.0, *, tid=17, xspan=None, bbox=None, **overrides):
    # 왜곡 없는 시험 카메라: x_px = 180 + 400*X/Z.
    if bbox is None:
        lo, hi = xspan if xspan is not None else (-0.1, 0.1)
        bbox = [180+400*lo/distance, 280, 180+400*hi/distance, 360]
    return dict(track_id=tid, class_id=0, class_name="person", conf=0.9,
                bbox=bbox, depth_median=distance) | overrides


def frame(fid, *objects, **overrides):
    return dict(frame_id=fid, image_width=360, image_height=640,
                detections=list(objects)) | overrides


class DecisionTests(unittest.TestCase):
    def setUp(self):
        self.engine = DecisionEngine(config(), camera())

    def test_stationary_after_two_seconds_all_stages_and_sides(self):
        for cid, name, x, side, pair in [(1, "bicycle", -.3, "left", ["L1","L2"]),
                                         (3, "motorcycle", .3, "right", ["R1","R2"]),
                                         (1, "bicycle", 0, "center", ["C1","C2"])]:
            for z, expected in [(4, "preview"), (3, "normal"), (2, "urgent"),
                                (1.25, "urgent"), (1.2, "stop")]:
                with self.subTest(name=name, z=z, side=side):
                    self.engine = DecisionEngine(config(), camera())
                    obj = detection(z, class_id=cid, class_name=name, xspan=(x-.05,x+.05))
                    for i, ms in enumerate([0, 500, 1000, 1500, 1999, 2000]):
                        out = self.engine.update(frame(i, obj, timestamp_ms=ms), now=i*.1)
                        cmd = out["command"]
                        self.assertEqual(cmd["level"], expected if ms == 2000 else "stop")
                        self.assertEqual(cmd["motors"], pair if ms == 2000 else ["C1","C2"])
                        self.assertEqual(cmd["motor_direction"], side if ms == 2000 else "center")
                    self.assertTrue(out["target"]["stationary_estimated"])
                    self.assertEqual(out["objects"][0]["level"], expected)
                    if side != "center":
                        self.assertTrue(cmd["changed"])

    def test_motion_or_track_switch_requires_new_observation(self):
        def bike(z=3, x=.3, tid=7):
            return detection(z, class_id=1, class_name="bicycle", xspan=(x-.05,x+.05), tid=tid)
        for changed in (bike(2.75), bike(x=-.3), bike(tid=8)):
            self.engine = DecisionEngine(config(), camera())
            for i in range(5):
                out = self.engine.update(frame(i, bike()), now=i*.5)
            self.assertEqual(out["command"]["level"], "normal")
            out = self.engine.update(frame(5, changed), now=2.1)
            self.assertEqual(out["command"]["motors"], ["C1", "C2"])
            self.assertFalse(out["target"]["stationary_estimated"])

    def test_missing_cached_or_untracked_samples_do_not_confirm(self):
        obj = detection(3, class_id=3, class_name="motorcycle")
        for kind in ("missing", "cached", "untracked", "gap", "drift"):
            self.engine = DecisionEngine(config(), camera())
            for i in range(9):
                if kind == "gap" and 2 <= i <= 4:
                    continue
                d = dict(obj)
                if kind == "cached" and i > 0:
                    d["depth_fresh"] = False
                if kind == "untracked":
                    d["track_id"] = None
                if kind == "drift":
                    d["depth_median"] -= .04*i
                objects = [] if kind == "missing" and i == 5 else [d]
                out = self.engine.update(frame(i, *objects), now=i*.25)
            self.assertEqual(out["command"]["level"], "stop", kind)
            self.assertFalse(out["target"]["stationary_estimated"], kind)

    def test_two_wheelers_stop_across_warning_range(self):
        for cid, name, span, side in ((1, "bicycle", (-0.4, -0.2), "left"),
                                      (3, "motorcycle", (0.2, 0.4), "right")):
            engine = DecisionEngine(config(), camera())
            for i, distance in enumerate((4.01, 4.0, 3.0, 2.0, 1.0, 3.99, 4.01)):
                obj = detection(distance, class_id=cid, class_name=name, xspan=span)
                out = engine.update(frame(i, obj), now=i/10)
                cmd = out["command"]
                if distance > 4:
                    self.assertEqual(cmd["level"], "off")
                else:
                    self.assertEqual(out["target"]["direction"], side)
                    self.assertEqual(cmd["level"], "stop")
                    self.assertEqual(cmd["motors"], ["C1", "C2"])

    def test_only_in_path_bicycle_overrides_urgent_person(self):
        person = detection(1.5)
        for i, (span, expected) in enumerate([((0.6, 0.8), "urgent"), ((0.2, 0.4), "stop")]):
            bike = detection(4, tid=18, class_id=1, class_name="bicycle", xspan=span)
            out = self.engine.update(frame(i, person, bike), now=i/10)
            self.assertEqual(out["command"]["level"], expected)

    def test_first_frame_close_object_stops_without_speed_or_id(self):
        obj = detection(1.0, xspan=(0.2, 0.4))
        del obj["track_id"]
        out = self.engine.update(frame(0, obj), now=0)
        self.assertEqual(out["target"]["direction"], "right")
        self.assertEqual(out["command"]["level"], "stop")
        self.assertEqual(out["command"]["direction"], "right")
        self.assertEqual(out["command"]["motors"], ["C1", "C2"])

    def test_original_image_dimensions_can_be_supplied_without_payload_dimensions(self):
        out = self.engine.update({"frame_id": 0, "detections": [detection()]}, image_size=(360, 640), now=0)
        self.assertEqual(out["command"]["level"], "normal")

    def test_current_wire_distance_and_optional_common_distance(self):
        out = self.engine.update(frame(0, detection()), now=0)
        self.assertEqual(out["target"]["distance_m"], 3.0)
        out = self.engine.update(frame(1, detection(distance_m=1.2)), now=0.1)
        self.assertEqual(out["command"]["level"], "stop")

    def test_body_corridor_and_direction_have_separate_boundaries(self):
        for span, expected in [((-0.6, -0.3), "left"), ((-0.2, 0.2), "center"), ((0.3, 0.6), "right")]:
            with self.subTest(span=span):
                e = DecisionEngine(config(), camera())
                out = e.update(frame(0, detection(2, xspan=span)), now=0)
                self.assertEqual(out["command"]["direction"], expected)

    def test_outside_corridor_is_not_warning_candidate(self):
        out = self.engine.update(frame(0, detection(2, xspan=(0.6, 0.8))), now=0)
        self.assertEqual(out["command"]["level"], "off")
        self.assertEqual(out["objects"][0]["reason"], "outside_path")

    def test_edge_overlap_counts_even_if_object_center_is_outside_corridor(self):
        out = self.engine.update(frame(0, detection(3, xspan=(0.45, 0.85))), now=0)
        self.assertEqual(out["command"]["direction"], "right")
        self.assertEqual(out["command"]["level"], "normal")
        self.assertEqual(out["command"]["motors"], ["R1", "R2"])

    def test_wide_object_covering_center_is_center(self):
        out = self.engine.update(frame(0, detection(2, xspan=(-0.8, 0.8))), now=0)
        self.assertEqual(out["command"]["direction"], "center")

    def test_warning_distance_hysteresis(self):
        distances = ((1.2, "stop"), (1.29, "stop"), (1.31, "urgent"),
                     (2.09, "urgent"), (2.11, "normal"), (3.09, "normal"),
                     (3.11, "preview"), (4.01, "off"))
        for fid, (distance, expected) in enumerate(distances):
            with self.subTest(distance=distance):
                result = self.engine.update(frame(fid, detection(distance)), now=fid * 0.1)
                self.assertEqual(result["command"]["level"], expected)

    def test_trial_warning_boundaries_are_inclusive_on_first_observation(self):
        boundaries = ((4.01, "off"), (4.0, "preview"), (3.01, "preview"), (3.0, "normal"),
                      (2.01, "normal"), (2.0, "urgent"), (1.21, "urgent"), (1.2, "stop"))
        for distance, expected in boundaries:
            with self.subTest(distance=distance):
                engine = DecisionEngine(config(), camera())
                out = engine.update(frame(0, detection(distance)), now=0)
                self.assertEqual(out["command"]["level"], expected)

    def test_missing_is_held_briefly_then_off_with_loss_status(self):
        self.engine.update(frame(0, detection(1.0)), now=0)
        out = self.engine.update(frame(1), now=0.1)
        self.assertEqual(out["status"], "held_missing")
        self.assertLessEqual(out["command"]["valid_for_ms"], 200)
        out = self.engine.tick(now=0.31)
        self.assertEqual(out["command"]["level"], "off")
        self.assertEqual(out["status"], "target_lost")

    def test_invalid_distance_does_not_become_zero_or_confirmed_clear(self):
        self.engine.update(frame(0, detection(1)), now=0)
        out = self.engine.update(frame(1, detection(depth_median=None)), now=0.1)
        self.assertEqual(out["status"], "held_missing")
        self.assertEqual(out["objects"][0]["reason"], "invalid_distance")
        out = self.engine.update(frame(2, detection(depth_median=None)), now=0.4)
        self.assertEqual(out["command"]["level"], "off")
        self.assertEqual(out["status"], "degraded")

    def test_confirmed_path_exit_clears_instead_of_being_treated_as_missing(self):
        self.engine.update(frame(0, detection()), now=0)
        out = self.engine.update(frame(1, detection(2, xspan=(0.7, 0.85))), now=0.1)
        self.assertEqual(out["command"]["level"], "off")
        self.assertEqual(out["status"], "ok")

    def test_urgent_preempts_normal_and_distance_breaks_tie(self):
        out = self.engine.update(frame(0, detection(3, tid=1), detection(2.2, tid=2)), now=0)
        self.assertEqual(out["target"]["track_id"], 2)
        out = self.engine.update(frame(1, detection(2.4, tid=1), detection(2, tid=2)), now=0.1)
        self.assertEqual(out["target"]["track_id"], 2)

    def test_nearest_person_wins_even_for_small_distance_difference(self):
        self.engine.update(frame(0, detection(3, tid=2)), now=0)
        out = self.engine.update(frame(1, detection(2.9, tid=1), detection(3, tid=2)), now=0.1)
        self.assertEqual(out["target"]["track_id"], 1)

    def test_nearest_two_wheeler_preempts_even_stopping_person(self):
        person = detection(1, tid=1)
        self.engine.update(frame(0, person), now=0)
        for i, (b, m, expected) in enumerate([(4, 3.9, 3), (3.8, 3.9, 2),
                                               (3.8, 3.7, 3), (4.1, 4.1, 1)], 1):
            bike = detection(b, tid=2, class_id=1, class_name="bicycle")
            moto = detection(m, tid=3, class_id=3, class_name="motorcycle")
            out = self.engine.update(frame(i, person, bike, moto), now=i/10)
            self.assertEqual(out["target"]["track_id"], expected)
            self.assertEqual(out["command"]["level"], "stop")
            self.assertEqual(out["command"]["motors"], ["C1", "C2"])

    def test_duplicate_and_old_frames_do_not_refresh_input_deadline(self):
        self.engine.update(frame(2, detection()), now=0)
        self.assertEqual(self.engine.update(frame(2, detection(1)), now=0.1)["status"], "ignored")
        self.engine.update(frame(1, detection(1)), now=0.9)
        out = self.engine.tick(now=1.01)
        self.assertEqual(out["status"], "stale")
        self.assertEqual(out["command"]["level"], "off")

    def test_no_new_frames_produces_stop_on_tick(self):
        self.engine.update(frame(0, detection()), now=0)
        out = self.engine.tick(now=1.1)
        self.assertEqual(out["status"], "stale")
        self.assertEqual(out["command"]["motors"], [])

    def test_missing_detections_field_is_error_not_normal_empty_frame(self):
        out = self.engine.update({"frame_id": 0, "image_width": 360, "image_height": 640}, now=0)
        self.assertEqual(out["status"], "degraded")
        self.assertEqual(out["reason"], "detections_required")

    def test_unsupported_classes_low_confidence_predictions_and_duplicate_ids(self):
        examples = [
            detection(class_id=25, class_name="umbrella"),
            detection(conf=0.1), detection(observed=False),
            detection(depth_median=math.nan), detection(distance_valid=False),
        ]
        for obj in examples:
            out = DecisionEngine(config(), camera()).update(frame(0, obj), now=0)
            self.assertEqual(out["command"]["level"], "off")
        out = self.engine.update(frame(0, detection(tid=4), detection(tid=4)), now=0)
        self.assertTrue(all(o["reason"] == "invalid_or_duplicate_track_id" for o in out["objects"]))

    def test_mismatched_or_missing_camera_produces_unknown_not_fake_metric_width(self):
        for cam in (None, camera(width=720)):
            out = DecisionEngine(config(), cam).update(frame(0, detection()), now=0)
            self.assertEqual(out["status"], "degraded")
            self.assertEqual(out["command"]["level"], "off")

    def test_session_reset_accepts_frame_zero_and_clears_old_hysteresis(self):
        self.engine.update(frame(10, detection(1)), now=0)
        out = self.engine.update(frame(0, detection(2.6), session_id="next"), now=0.1)
        self.assertEqual(out["command"]["level"], "normal")
        self.assertEqual(out["session_id"], "next")

    def test_repeated_same_output_does_not_request_pattern_restart(self):
        first = self.engine.update(frame(0, detection()), now=0)
        second = self.engine.update(frame(1, detection()), now=0.1)
        self.assertTrue(first["command"]["changed"])
        self.assertFalse(second["command"]["changed"])
        self.assertGreater(second["command"]["command_seq"], first["command"]["command_seq"])

    def test_supplied_stale_source_age_rejected_even_if_just_received(self):
        out = self.engine.update(frame(0, detection(1), frame_age_ms=600), now=0)
        self.assertEqual(out["reason"], "stale_or_invalid_source_age")
        self.assertEqual(out["command"]["level"], "off")

    def test_clock_cannot_go_backwards(self):
        self.engine.tick(now=1)
        with self.assertRaises(ValueError):
            self.engine.tick(now=0)

    def test_invalid_threshold_configuration_rejected(self):
        with self.assertRaises(ValueError):
            config(urgent_distance_m=3)


class CameraTests(unittest.TestCase):
    def test_pinhole_metric_coordinates(self):
        self.assertEqual(camera().lateral_span([140, 280, 220, 360], 2, distance_kind="z"), (-0.2, 0.2))

    def test_mirrored_image_swaps_direction(self):
        lo, hi = camera(mirrored=True).lateral_span([240, 280, 300, 360], 2, distance_kind="z")
        self.assertLess(hi, 0)

    def test_range_is_not_treated_as_axial_depth(self):
        cam = camera()
        z_span = cam.lateral_span([240, 280, 300, 360], 2, distance_kind="z")
        range_span = cam.lateral_span([240, 280, 300, 360], 2, distance_kind="range")
        self.assertLess(range_span[1], z_span[1])

    def test_supplied_glasses_calibration_inverse_reprojection(self):
        path = Path(__file__).resolve().parents[2] / "server/depth/da3_metric/calib/intrinsics_low_360x640.json"
        if not path.exists():
            self.skipTest("팀원 폴더가 없는 다른 컴퓨터에서는 독립 시험만 실행")
        cam = CameraCalibration.from_json(path)
        for u, v in ((0, 0), (360, 640), (180, 320), (300, 500), (60, 100)):
            x, y = cam.normalized_ray(u, v)
            dx, dy = cam._distort(x, y)
            self.assertAlmostEqual(dx*cam.fx+cam.cx, u, places=5)
            self.assertAlmostEqual(dy*cam.fy+cam.cy, v, places=5)


if __name__ == "__main__":
    unittest.main()
