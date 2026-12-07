"""Pytest configuration for the backend verified-auth guard suite (issue #10).

Puts ``backend/api`` on ``sys.path`` so ``import main`` works without installing
the API as a package. Importing ``main`` is side-effect free with respect to the
database and the network: configuration is read from ``os.getenv`` and MySQL is
only touched inside request handlers and the FastAPI ``startup`` event, neither
of which these unit tests exercise. No ``.env`` file is read.
"""
import os
import sys

_API_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), os.pardir, "api"))
if _API_DIR not in sys.path:
    sys.path.insert(0, _API_DIR)
