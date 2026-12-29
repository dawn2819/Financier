package com.financier.app.ui.news

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.financier.app.R
import com.financier.app.common.AppAudio
import com.financier.app.data.news.FinancialNewsManager
import com.financier.app.data.news.NewsItem
import com.financier.app.databinding.FragmentFinancialNewsFeedBinding
import kotlinx.coroutines.launch

class FinancialNewsFeedFragment : Fragment() {

    private var _binding: FragmentFinancialNewsFeedBinding? = null
    private val binding get() = _binding!!

    private lateinit var newsAdapter: NewsAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentFinancialNewsFeedBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.toolbar.setNavigationOnClickListener {
            AppAudio.playClick(requireContext())
            findNavController().navigateUp()
        }

        setupRecyclerView()
        setupSwipeRefresh()
        loadNews(forceRefresh = false)
    }

    private fun setupRecyclerView() {
        newsAdapter = NewsAdapter { item ->
            val ctx = context ?: return@NewsAdapter
            AppAudio.playClick(ctx)
            ArticleReaderActivity.open(
                context = ctx,
                url = item.link,
                title = item.title,
                source = item.source
            )
        }

        binding.rvNews.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = newsAdapter
        }
    }

    private fun setupSwipeRefresh() {
        binding.swipeRefresh.setOnRefreshListener {
            loadNews(forceRefresh = true)
        }
    }

    private fun loadNews(forceRefresh: Boolean) {
        val current = _binding ?: return
        if (!current.swipeRefresh.isRefreshing) {
            current.progressLoading.visibility = View.VISIBLE
        }
        current.tvEmptyNews.visibility = View.GONE

        val appCtx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val newsList = FinancialNewsManager.getNews(appCtx, forceRefresh = forceRefresh)
                val b = _binding ?: return@launch
                newsAdapter.submitList(newsList)
                b.tvEmptyNews.visibility = if (newsList.isEmpty()) View.VISIBLE else View.GONE
            } catch (_: Exception) {
                val b = _binding ?: return@launch
                b.tvEmptyNews.visibility = View.VISIBLE
            } finally {
                val b = _binding
                if (b != null) {
                    b.progressLoading.visibility = View.GONE
                    b.swipeRefresh.isRefreshing = false
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class NewsAdapter(
        private val onItemClick: (NewsItem) -> Unit
    ) : ListAdapter<NewsItem, NewsAdapter.NewsViewHolder>(DIFF) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): NewsViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_news_card, parent, false)
            return NewsViewHolder(view, onItemClick)
        }

        override fun onBindViewHolder(holder: NewsViewHolder, position: Int) {
            holder.bind(getItem(position))
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<NewsItem>() {
                override fun areItemsTheSame(a: NewsItem, b: NewsItem) = a.link == b.link && a.title == b.title
                override fun areContentsTheSame(a: NewsItem, b: NewsItem) = a == b
            }
        }

        class NewsViewHolder(
            itemView: View,
            private val onItemClick: (NewsItem) -> Unit
        ) : RecyclerView.ViewHolder(itemView) {
            private val tvSource: TextView = itemView.findViewById(R.id.tv_news_source)
            private val tvTime: TextView = itemView.findViewById(R.id.tv_news_time)
            private val tvTitle: TextView = itemView.findViewById(R.id.tv_news_title)
            private val tvDesc: TextView = itemView.findViewById(R.id.tv_news_desc)

            fun bind(item: NewsItem) {
                tvSource.text = item.source
                tvTime.text = item.pubDate
                tvTitle.text = item.title
                tvDesc.text = item.description

                itemView.setOnClickListener {
                    onItemClick(item)
                }
            }
        }
    }
}
