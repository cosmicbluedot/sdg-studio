from __future__ import annotations

from typing import Any, Iterator

from .assertions import assert_sdg_slice
from .vending import SdgSlice, vend_slice

try:
    import pytest
except ImportError:  # pragma: no cover
    pytest = None  # type: ignore[assignment]


class SdgSession:
    """Imperative helper exposed by the `sdg` fixture when `@pytest.mark.sdg` is absent."""

    def __init__(self) -> None:
        self._slices: list[SdgSlice] = []

    def vend(self, **kwargs: Any) -> SdgSlice:
        sliced = vend_slice(**kwargs)
        self._slices.append(sliced)
        return sliced

    def assert_valid(self, slice_data: SdgSlice | dict[str, Any], **kwargs: Any) -> None:
        assert_sdg_slice(slice_data, **kwargs)

    def release_all(self) -> None:
        errors: list[Exception] = []
        while self._slices:
            sliced = self._slices.pop()
            try:
                sliced.release()
            except Exception as exc:  # noqa: BLE001
                errors.append(exc)
        if errors:
            raise errors[0]


def _vend_from_marker(marker: Any) -> SdgSlice:
    kwargs = dict(marker.kwargs) if marker is not None else {}
    return vend_slice(**kwargs)


def pytest_configure(config: Any) -> None:
    config.addinivalue_line(
        "markers",
        "sdg(project=..., scenario=..., project_file=..., rows=..., seed=..., tables=..., "
        "include_children=..., format=..., server_url=..., api_key=..., ttl_seconds=..., "
        "burn_after_use=..., skip_rollback=...): vend an SDG Studio dataset slice for the test.",
    )


if pytest is not None:

    @pytest.fixture
    def sdg_slice(request: Any) -> Iterator[SdgSlice]:
        marker = request.node.get_closest_marker("sdg")
        sliced = _vend_from_marker(marker)
        try:
            yield sliced
        finally:
            sliced.release()

    @pytest.fixture
    def sdg(request: Any) -> Iterator[SdgSlice | SdgSession]:
        marker = request.node.get_closest_marker("sdg")
        if marker is not None:
            sliced = _vend_from_marker(marker)
            try:
                yield sliced
            finally:
                sliced.release()
        else:
            session = SdgSession()
            try:
                yield session
            finally:
                session.release_all()
