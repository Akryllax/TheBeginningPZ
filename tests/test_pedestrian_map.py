"""Pedestrian tile classification regressions independent of game files."""

import sys
from pathlib import Path
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
from pedestrian_map import classify


class PedestrianMapTests(unittest.TestCase):
    def test_missing_is_unknown(self):
        self.assertEqual(classify([], {}), bytes(4))
        self.assertEqual(classify(["unknown"], {}), bytes(4))

    def test_wall_door_and_unsupported_are_distinct(self):
        floor = {"solidfloor": ""}

        def value(props):
            return classify(["floor", "edge"], {"floor": floor, "edge": props})

        self.assertEqual(value({"collideN": ""})[1], 0)
        self.assertEqual(value({"collideN": "", "doorN": ""})[1], 2)
        self.assertEqual(value({"collideN": "", "WindowN": ""})[1], 3)
        self.assertEqual(value({"collideW": "", "HoppableW": ""})[2], 4)
        self.assertEqual(value({"WallN": ""})[1], 5)
        self.assertEqual(value({"WallNWTrans": ""})[1:3], bytes((5, 5)))
        self.assertEqual(value({"DoorWallWTrans": ""})[2], 2)
        self.assertEqual(value({"UnbreakableWindowW": ""})[2], 5)
        self.assertEqual(value({"TallHoppableN": ""})[1], 5)
        self.assertEqual(value({"WallSE": ""})[0], 1)
        self.assertEqual(value({"solid": ""})[0], 1)
        self.assertEqual(value({"FootstepMaterial": "Gravel"})[0], 3)


if __name__ == "__main__":
    unittest.main()
