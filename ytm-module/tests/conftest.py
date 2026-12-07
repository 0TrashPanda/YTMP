def pytest_configure(config):
    config.addinivalue_line("markers", "try_first: update.py tries a downloaded yt-dlp in a new Python, as in the app")
